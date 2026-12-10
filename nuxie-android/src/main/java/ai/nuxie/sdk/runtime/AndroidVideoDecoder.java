package ai.nuxie.sdk.runtime;

import android.annotation.TargetApi;
import android.content.Context;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.media.AudioManager;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaPlayer;
import android.media.MediaTimestamp;
import android.media.PlaybackParams;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Decoder/audio owner only: no View, no overlay, and no GL. MediaPlayer
 * decodes into an ImageReader, and each frame goes to the runtime's Vulkan
 * renderer in its hardware buffer, which the runtime imports and converts on
 * the GPU; no pixels pass through the CPU. Needs Android 9 (API 28) for
 * Image.getHardwareBuffer; on older versions opening fails and the video
 * reports an error. All media mutations use one worker.
 * Sources are retained, verified local files supplied by SDK acquisition;
 * this owner never downloads media.
 */
final class AndroidVideoDecoder {
  /** A decoded frame in the decoder's hardware buffer. Close it once presented. */
  @TargetApi(Build.VERSION_CODES.P)
  public static final class Frame {
    public final long generation;
    public final double seconds;
    public final HardwareBuffer buffer;
    /** The picture's edges in buffer pixels; decoders may pad the buffer. */
    public final int cropLeft, cropTop, cropRight, cropBottom;
    /** Clockwise rotation from buffer to display: 0, 90, 180 or 270. */
    public final int rotationDegrees;
    /**
     * Displayed width and height after the rotation, as MediaPlayer reports
     * them. Video with non-square pixels displays wider or taller than its
     * crop.
     */
    public final int displayWidth, displayHeight;
    /** Y'CbCr matrix: 1 BT.601, 2 BT.709, 3 BT.2020. */
    public final int colorMatrix;
    /** 1 limited range, 2 full range. */
    public final int colorRange;
    private final Image image;
    Frame(long generation, double seconds, Image image, int rotationDegrees,
          int displayWidth, int displayHeight, int colorMatrix, int colorRange) {
      this.generation = generation;
      this.seconds = seconds;
      this.image = image;
      this.buffer = image.getHardwareBuffer();
      Rect crop = image.getCropRect();
      this.cropLeft = crop.left;
      this.cropTop = crop.top;
      this.cropRight = crop.right;
      this.cropBottom = crop.bottom;
      this.rotationDegrees = rotationDegrees;
      this.displayWidth = displayWidth;
      this.displayHeight = displayHeight;
      this.colorMatrix = colorMatrix;
      this.colorRange = colorRange;
    }
    /** Displayed width. */
    public int width() {
      return displayWidth;
    }
    /** Displayed height. */
    public int height() {
      return displayHeight;
    }
    /** Returns the buffer to the decoder. */
    public void close() {
      buffer.close();
      image.close();
    }
  }
  public static final class Clock {
    public final long generation;
    public final double seconds, rate;
    public final boolean playing;
    Clock(long generation, double seconds, double rate, boolean playing) {
      this.generation = generation;
      this.seconds = seconds;
      this.rate = rate;
      this.playing = playing;
    }
  }
  private static final class ClockSnapshot {
    final long epoch, generation, captured, anchor;
    final double seconds, rate;
    ClockSnapshot(long epoch, long generation, long captured, long anchor,
                  double seconds, double rate) {
      this.epoch = epoch;
      this.generation = generation;
      this.captured = captured;
      this.anchor = anchor;
      this.seconds = seconds;
      this.rate = rate;
    }
  }
  private final AtomicLong clockEpoch = new AtomicLong();
  private final AtomicBoolean clockRefreshPending = new AtomicBoolean();
  private volatile ClockSnapshot clockSnapshot;
  private void invalidateClock() {
    clockEpoch.incrementAndGet();
    clockSnapshot = null;
  }
  @SuppressWarnings("deprecation")
  private void refreshClock(long epoch) {
    try {
      if (closed || !ready || seeking || failure != null ||
          clockEpoch.get() != epoch)
        return;
      MediaTimestamp timestamp = player.getTimestamp();
      if (timestamp == null || timestamp.getAnchorMediaTimeUs() < 0)
        return;
      long anchor = android.os.Build.VERSION.SDK_INT >= 29
                        ? timestamp.getAnchorSystemNanoTime()
                        : timestamp.getAnchorSytemNanoTime();
      double rate = timestamp.getMediaClockRate();
      if ((Double.isNaN(rate) || Double.isInfinite(rate)) || rate < 0)
        return;
      clockSnapshot = new ClockSnapshot(
          epoch, generation, System.nanoTime(), anchor,
          timestamp.getAnchorMediaTimeUs() / 1_000_000.0, rate);
    } catch (Exception e) {
      fail("media clock: " + e);
    } finally {
      clockRefreshPending.set(false);
    }
  }
  // All MediaPlayer calls stay on its owner thread. At most one refresh is
  // queued; stale observations are unavailable rather than extrapolated
  // forever.
  public Clock clock() {
    if (closed || failure != null)
      return null;
    long epoch = clockEpoch.get();
    if (clockRefreshPending.compareAndSet(false, true) &&
        !handler.post(() -> refreshClock(epoch)))
      clockRefreshPending.set(false);
    ClockSnapshot sample = clockSnapshot;
    long now = System.nanoTime();
    if (sample == null || sample.epoch != epoch || now - sample.captured < 0 ||
        now - sample.captured > 100_000_000L)
      return null;
    double seconds =
        sample.seconds + (now - sample.anchor) / 1_000_000_000.0 * sample.rate;
    if ((Double.isNaN(seconds) || Double.isInfinite(seconds)) || seconds < 0)
      return null;
    return new Clock(sample.generation, Math.min(seconds, duration),
                     sample.rate, playing && !ended && sample.rate > 0);
  }
  private final HandlerThread thread;
  private final Handler handler;
  private final int maxFrameBytes;
  private volatile boolean ready, playing, ended, closed;
  private volatile String failure;
  private volatile double duration;
  private double lastVideoSampleSeconds = Double.NaN;
  static final int SEEK_LIMIT_SCAN_SAMPLES = 100_000;
  private Frame latest;
  private MediaPlayer player;
  private ImageReader reader;
  static final int AUDIO_POLICY_AMBIENT = 0;
  static final int AUDIO_POLICY_MIX = 1;
  static final int AUDIO_POLICY_DUCK = 2;
  static final int AUDIO_POLICY_EXCLUSIVE = 3;

  /**
   * Maps wire audio policy (`Video.audioPolicy` 60010) to the Android
   * AudioManager focus request kind, or `0` when no audio focus should be
   * requested (`ambient` / `mix`, muted, or `volume <= 0`).
   */
  static int focusRequestKindForPolicy(int audioPolicy, float volume) {
    if (!(volume > 0f))
      return 0;
    if (audioPolicy == AUDIO_POLICY_DUCK)
      return AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK;
    if (audioPolicy == AUDIO_POLICY_EXCLUSIVE)
      return AudioManager.AUDIOFOCUS_GAIN_TRANSIENT;
    return 0;
  }

  /** An image that arrived during a seek, held until the seek commits. */
  private Image latchedDuringSeek;
  /** An initial frame that arrived during prepareAsync before onPrepared. */
  private Image latchedBeforeReady;
  private int rotationDegrees, displayWidth, displayHeight, colorMatrix, colorRange;
  private volatile long generation;
  private volatile boolean seeking;
  private volatile boolean pausedFirstFramePending;
  private final AtomicInteger pendingSeekActions = new AtomicInteger(0);
  private boolean wantsPlay;
  private volatile double queuedSeek = -1;
  private long queuedGeneration;
  private float rate = 1, volume = 0;
  private final AudioManager audio;
  private final Context application;
  private boolean routeReceiverRegistered;
  private final BroadcastReceiver routeReceiver = new BroadcastReceiver() {
    @Override public void onReceive(Context context, Intent intent) {
      if (!AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction()) ||
          closed || !(volume > 0f) || !wantsPlay) return;
      invalidateClock();
      wantsPlay = false;
      playing = false;
      interrupted = false;
      permanentLoss.set(true);
      try {
        if (ready) player.pause();
        releaseFocus();
      } catch (RuntimeException error) { fail("audio route change: " + error); }
      notifyStateChanged();
    }
  };
  private int audioPolicy;
  private boolean ownsFocus;
  private int ownedFocusKind;
  private volatile boolean interrupted;
  private final AtomicBoolean interruptionEnded = new AtomicBoolean();
  private final AtomicBoolean permanentLoss = new AtomicBoolean();
  private final AtomicLong playBlockedGeneration = new AtomicLong(-1L);
  private volatile Runnable stateListener;
  public void setStateListener(Runnable listener) { stateListener = listener; }
  private void notifyStateChanged() {
    Runnable listener = stateListener;
    if (listener != null && !closed) {
      listener.run();
    }
  }
  private final AudioManager.OnAudioFocusChangeListener focusListener =
      this::focusChanged;
  private void focusChanged(int change) {
    invalidateClock();
    handler.post(() -> {
      if (closed)
        return;
      if (change == AudioManager.AUDIOFOCUS_GAIN) {
        if (interrupted) interruptionEnded.set(true);
        interrupted = false;
        player.setVolume(volume, volume);
      } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
        player.setVolume(volume * 0.2f, volume * 0.2f);
      } else {
        if (ready)
          player.pause();
        playing = false;
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
          permanentLoss.set(true);
          interrupted = false;
          ownsFocus = false;
          ownedFocusKind = 0;
          wantsPlay = false;
        } else
          interrupted = true;
      }
      notifyStateChanged();
    });
  }
  AndroidVideoDecoder(Context application, java.io.File source, long generation,
                     int maxFrameBytes, int audioPolicy) {
    if (!source.isFile() || maxFrameBytes <= 0 || maxFrameBytes > 67_108_864)
      throw new IllegalArgumentException("invalid local video source or frame budget");
    this.audio =
        (AudioManager)application.getApplicationContext().getSystemService(
            Context.AUDIO_SERVICE);
    this.audioPolicy = audioPolicy;
    this.application = application.getApplicationContext();
    this.generation = generation;
    this.maxFrameBytes = maxFrameBytes;
    this.thread = new HandlerThread("NuxieVideo");
    thread.start();
    handler = new Handler(thread.getLooper());
    handler.post(() -> open(source));
  }

  AndroidVideoDecoder(AudioManager audio, MediaPlayer player, long generation,
                      int audioPolicy, boolean ready, boolean wantsPlay, boolean playing) {
    this(audio, player, null, generation, audioPolicy, ready, wantsPlay, playing);
  }

  AndroidVideoDecoder(AudioManager audio, MediaPlayer player, Handler handler, long generation,
                      int audioPolicy, boolean ready, boolean wantsPlay, boolean playing) {
    this.audio = audio;
    this.application = null;
    this.thread = null;
    this.handler = handler;
    this.maxFrameBytes = 64 * 1024 * 1024;
    this.audioPolicy = audioPolicy;
    this.generation = generation;
    this.player = player;
    this.ready = ready;
    this.wantsPlay = wantsPlay;
    this.playing = playing;
  }
  private void open(java.io.File source) {
    try {
      // System-only broadcast: delivered on the decoder owner thread. A noisy
      // transition pauses audible media until a new authored play command.
      application.registerReceiver(routeReceiver,
          new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), null, handler);
      routeReceiverRegistered = true;
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P)
        throw new IllegalStateException("video frames need Android 9");
      int[] size = readTrack(source);
      checkBudget(size[0], size[1]);
      lastVideoSampleSeconds = seekLimitSeconds(source, SEEK_LIMIT_SCAN_SAMPLES);
      // Four images: one the runtime is importing, the latest, one held
      // across a seek and one being decoded. PRIVATE images take the
      // decoder's own size.
      reader = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                   ? ImageReader.newInstance(size[0], size[1], ImageFormat.PRIVATE, 4,
                                             HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
                   : ImageReader.newInstance(size[0], size[1], ImageFormat.PRIVATE, 4);
      reader.setOnImageAvailableListener(r -> onFrame(), handler);
      player = new MediaPlayer();
      player.setVolume(0, 0);
      player.setSurface(reader.getSurface());
      player.setOnVideoSizeChangedListener((p, w, h) -> {
        try {
          checkBudget(w, h);
          displayWidth = w;
          displayHeight = h;
        } catch (Exception e) {
          fail(e.toString());
        }
      });
      player.setOnPreparedListener(p -> {
        duration = p.getDuration() / 1000.0;
        ready = true;
        if (queuedSeek >= 0) {
          if (latchedBeforeReady != null) {
            latchedBeforeReady.close();
            latchedBeforeReady = null;
          }
          double target = queuedSeek;
          long token = queuedGeneration;
          queuedSeek = -1;
          beginSeek(target, token);
        } else if (latchedBeforeReady != null) {
          Image initial = latchedBeforeReady;
          latchedBeforeReady = null;
          present(initial);
        }
        notifyStateChanged();
      });
      player.setOnCompletionListener(p -> {
        invalidateClock();
        playing = false;
        ended = true;
        notifyStateChanged();
      });
      player.setOnErrorListener((p, what, extra) -> {
        fail("MediaPlayer " + what + ":" + extra);
        return true;
      });
      player.setOnSeekCompleteListener(p -> {
        if (queuedSeek >= 0) {
          double target = queuedSeek;
          long token = queuedGeneration;
          queuedSeek = -1;
          beginSeek(target, token);
        } else {
          seeking = false;
          Image latched = latchedDuringSeek;
          latchedDuringSeek = null;
          if (latched != null)
            present(latched);
          if (wantsPlay && !interrupted && acquireFocus()) {
            try {
              // Rate commands received while preparing/seeking are deferred.
              // Apply the retained rate before any resumed media is played.
              p.setPlaybackParams(new PlaybackParams().setSpeed(rate));
              p.start();
              playing = true;
            } catch (Exception e) {
              fail("resume after seek: " + e);
            }
          }
          notifyStateChanged();
        }
      });
      try (java.io.FileInputStream input = new java.io.FileInputStream(source)) {
        player.setDataSource(input.getFD());
      }
      player.prepareAsync();
    } catch (Exception e) {
      fail(e.toString());
    }
  }
  /**
   * Width, height, rotation and color from the file's video track. The color
   * is what the decoder tags its output with: the stream's own description,
   * or Android's defaults for streams without one (limited range; BT.2020
   * from 4K, BT.601 up to 720x576, BT.709 between). The runtime's Vulkan
   * conversion needs it because drivers' own suggestions are not reliable.
   */
  @TargetApi(Build.VERSION_CODES.P)
  private int[] readTrack(java.io.File source) throws java.io.IOException {
    MediaExtractor extractor = new MediaExtractor();
    try (java.io.FileInputStream input = new java.io.FileInputStream(source)) {
      extractor.setDataSource(input.getFD());
      for (int track = 0; track < extractor.getTrackCount(); track++) {
        MediaFormat format = extractor.getTrackFormat(track);
        String mime = format.getString(MediaFormat.KEY_MIME);
        if (mime == null || !mime.startsWith("video/"))
          continue;
        int width = integer(format, MediaFormat.KEY_WIDTH, 0);
        int height = integer(format, MediaFormat.KEY_HEIGHT, 0);
        rotationDegrees = integer(format, MediaFormat.KEY_ROTATION, 0);
        // Non-square pixels widen the picture. MediaPlayer's own video size
        // replaces this estimate once it reports one.
        int sarWidth = integer(format, "sar-width", 1), sarHeight = integer(format, "sar-height", 1);
        int shown = sarWidth > 0 && sarHeight > 0 ? (int)((long)width * sarWidth / sarHeight) : width;
        boolean turned = rotationDegrees % 180 != 0;
        displayWidth = Math.max(1, turned ? height : shown);
        displayHeight = Math.max(1, turned ? shown : height);
        colorMatrix = matrix(integer(format, MediaFormat.KEY_COLOR_STANDARD, 0), width, height);
        colorRange = integer(format, MediaFormat.KEY_COLOR_RANGE, 0) ==
                             MediaFormat.COLOR_RANGE_FULL ? 2 : 1;
        return new int[] {Math.max(1, width), Math.max(1, height)};
      }
      throw new IllegalArgumentException("source has no video track");
    } finally {
      extractor.release();
    }
  }
  /**
   * The final video sample's time when a seek past it may be limited to it,
   * otherwise NaN. MediaPlayer can finish a paused seek beyond the last video
   * sample without producing an image. Limiting such a seek keeps it inside
   * the last image's display time only when no audio runs past the video; a
   * file with audio after its last image keeps every seek where it was asked.
   * Reading stops after `sampleLimit` samples per track. Any failure or limit
   * skips the seek limit and never fails opening the video.
   *
   * AAC encoders delay audio by 1,024 to 2,112 samples and pad its end by up to
   * 1,023 more. A platform that does not apply the file's edit list reports both
   * as audio ending up to 3,135 samples late, just over three audio frames (71 ms
   * at 44.1 kHz). Audio counts as running past the video only when it ends more
   * than four of its own frames after the last image, at least 50 ms and at most
   * 200 ms, so that delay and padding never decide it.
   */
  static double seekLimitSeconds(java.io.File source, int sampleLimit) {
    MediaExtractor extractor = new MediaExtractor();
    try (java.io.FileInputStream input = new java.io.FileInputStream(source)) {
      extractor.setDataSource(input.getFD());
      int video = -1;
      java.util.List<Integer> audio = new java.util.ArrayList<>();
      for (int track = 0; track < extractor.getTrackCount(); track++) {
        String mime = extractor.getTrackFormat(track).getString(MediaFormat.KEY_MIME);
        if (mime == null)
          continue;
        if (mime.startsWith("video/") && video < 0)
          video = track;
        else if (mime.startsWith("audio/"))
          audio.add(track);
      }
      if (video < 0)
        return Double.NaN;
      long[] videoTail = lastSampleTimes(extractor, video, sampleLimit);
      if (videoTail == null)
        return Double.NaN;
      // The last image is shown until its own frame interval has passed.
      long frameUs = sampleLength(videoTail);
      if (frameUs <= 0)
        return Double.NaN;
      long imageEndUs = videoTail[0] + frameUs;
      for (int track : audio) {
        long[] audioTail = lastSampleTimes(extractor, track, sampleLimit);
        if (audioTail == null)
          return Double.NaN;
        long audioFrameUs = Math.max(0, sampleLength(audioTail));
        long toleranceUs = Math.min(200_000, Math.max(50_000, 4 * audioFrameUs));
        if (audioTail[0] + audioFrameUs > imageEndUs + toleranceUs)
          return Double.NaN;
      }
      return videoTail[0] / 1_000_000.0;
    } catch (Exception e) {
      return Double.NaN;
    } finally {
      extractor.release();
    }
  }
  /**
   * The last sample's length: the gap from the sample before it, or, when the
   * last sample is the only one read (a sync frame), the rest of the track.
   */
  private static long sampleLength(long[] tail) {
    return tail[1] >= 0 ? tail[0] - tail[1] : tail[2] - tail[0];
  }
  /**
   * The latest and second latest presentation times near the track's end and
   * the track's duration, or null.
   */
  private static long[] lastSampleTimes(MediaExtractor extractor, int track, int sampleLimit) {
    MediaFormat format = extractor.getTrackFormat(track);
    if (!format.containsKey(MediaFormat.KEY_DURATION))
      return null;
    long durationUs = format.getLong(MediaFormat.KEY_DURATION);
    if (durationUs <= 0)
      return null;
    extractor.selectTrack(track);
    try {
      extractor.seekTo(durationUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
      long last = -1, previous = -1;
      int samples = 0;
      while (extractor.getSampleTrackIndex() >= 0) {
        if (++samples > sampleLimit)
          return null;
        long time = extractor.getSampleTime();
        if (time > last) {
          previous = last;
          last = time;
        } else if (time < last && time > previous) {
          previous = time;
        }
        if (!extractor.advance())
          break;
      }
      return last < 0 ? null : new long[] {last, previous, durationUs};
    } finally {
      extractor.unselectTrack(track);
    }
  }
  private static int integer(MediaFormat format, String key, int fallback) {
    return format.containsKey(key) ? format.getInteger(key) : fallback;
  }
  @TargetApi(Build.VERSION_CODES.P)
  private static int matrix(int standard, int width, int height) {
    switch (standard) {
    case MediaFormat.COLOR_STANDARD_BT601_PAL:
    case MediaFormat.COLOR_STANDARD_BT601_NTSC:
      return 1;
    case MediaFormat.COLOR_STANDARD_BT709:
      return 2;
    case MediaFormat.COLOR_STANDARD_BT2020:
      return 3;
    default:
      if (width >= 3840 || height >= 3840 || (long)width * height >= 3840L * 1634)
        return 3;
      if ((width <= 720 && height <= 576) || (height <= 720 && width <= 576))
        return 1;
      return 2;
    }
  }
  private void checkBudget(int w, int h) {
    if (w <= 0 || h <= 0 || (long)w * h * 4 > maxFrameBytes)
      throw new IllegalArgumentException("video frame exceeds budget");
  }
  private void onFrame() {
    if (closed || failure != null)
      return;
    Image image = null;
    try {
      image = reader.acquireLatestImage();
      if (image == null)
        return;
      if (seeking) {
        // A paused seek may deliver its only frame before onSeekComplete.
        // Keep the image until that seek is committed.
        if (latchedDuringSeek != null)
          latchedDuringSeek.close();
        latchedDuringSeek = image;
        image = null;
        return;
      }
      if (!ready) {
        // Some codecs decode frame 0 during prepareAsync before onPrepared.
        // Hold it until ready = true so omitted-poster paused videos can
        // display frame 0 immediately without dropping it (UNIV-8051).
        if (latchedBeforeReady != null)
          latchedBeforeReady.close();
        latchedBeforeReady = image;
        image = null;
        return;
      }
      Image latestImage = image;
      image = null;
      present(latestImage);
    } catch (Exception e) {
      fail(e.toString());
    } finally {
      if (image != null)
        image.close();
    }
  }
  /**
   * Publishes `image` as the latest frame, or closes it when it cannot be.
   * Images exist only after open() passed its Android 9 check.
   */
  @TargetApi(Build.VERSION_CODES.P)
  private void present(Image image) {
    if (closed || failure != null || !ready || seeking) {
      image.close();
      return;
    }
    try {
      observeDecoderInfo();
      checkBudget(displayWidth, displayHeight);
      Frame frame = new Frame(generation, player.getCurrentPosition() / 1000.0,
                              image, rotationDegrees, displayWidth, displayHeight,
                              colorMatrix, colorRange);
      if ((frame.buffer.getUsage() & HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE) == 0) {
        frame.close();
        throw new IllegalStateException("decoded video buffers cannot be sampled by the GPU");
      }
      publishPresentedFrame(frame);
    } catch (Exception e) {
      image.close();
      fail(e.toString());
    }
  }
  void publishPresentedFrame(Frame frame) {
    synchronized (this) {
      if (latest != null)
        latest.close();
      latest = frame;
    }
    if (!playing) {
      notifyStateChanged();
    }
  }
  public void action(int action, double value, long token) {
    actionBatch(new int[] {action}, new double[] {value}, new long[] {token});
  }
  public void actionBatch(int[] kinds, double[] values, long[] tokens) {
    if (kinds.length == 0)
      return;
    if (kinds.length != values.length || kinds.length != tokens.length)
      throw new IllegalArgumentException("video action batch length mismatch");
    invalidateClock();
    if (closed)
      return;
    final int[] batchKinds = kinds.clone();
    final double[] batchValues = values.clone();
    final long[] batchTokens = tokens.clone();
    final boolean tracksSeek = batchContainsSeekOrEndedReplay(batchKinds);
    if (tracksSeek) {
      pendingSeekActions.incrementAndGet();
    }
    Runnable work = () -> {
      try {
        applyActionBatch(batchKinds, batchValues, batchTokens, null);
      } finally {
        if (tracksSeek) {
          pendingSeekActions.decrementAndGet();
        }
      }
    };
    if (handler != null) {
      if (!handler.post(work) && tracksSeek) {
        pendingSeekActions.decrementAndGet();
      }
    } else {
      work.run();
    }
  }

  private boolean batchContainsSeekOrEndedReplay(int[] kinds) {
    for (int kind : kinds) {
      if (kind == 2 || (kind == 0 && ended))
        return true;
    }
    return false;
  }

  void applyActionBatch(int[] batchKinds, double[] batchValues, long[] batchTokens,
                        Runnable afterEachAction) {
    if (closed || failure != null)
      return;
    boolean audioBlockedInBatch = false;
    long blockedGenerationInBatch = -1L;
    try {
      for (int i = 0; i < batchKinds.length; i++) {
        int action = batchKinds[i];
        double value = batchValues[i];
        long token = batchTokens[i];
        switch (action) {
        case 0:
          if (audioBlockedInBatch)
            break;
          wantsPlay = true;
          if (ready && !seeking && !interrupted) {
            if (ended) {
              // Unpausing / bare play on an ended video rewinds to 0 and replays (UNIV-8051).
              ended = false;
              synchronized (this) {
                if (latest != null)
                  latest.close();
                latest = null;
              }
              beginSeek(0.0, generation);
            } else if (acquireFocus(false)) {
              playBlockedGeneration.set(-1L);
              player.setPlaybackParams(new PlaybackParams().setSpeed(rate));
              player.start();
              playing = true;
            } else {
              audioBlockedInBatch = true;
              blockedGenerationInBatch = generation;
            }
          }
          break;
        case 1:
          wantsPlay = false;
          if (ready)
            player.pause();
          playing = false;
          // Retain the focus request during transient loss so Android can
          // deliver AUDIOFOCUS_GAIN. Runtime intent decides whether to resume.
          if (!interrupted) releaseFocus();
          break;
        case 2:
          synchronized (this) {
            if (latest != null)
              latest.close();
            latest = null;
          }
          ended = false;
          if (seeking || !ready) {
            queuedSeek = value;
            queuedGeneration = token;
            if (!ready)
              generation = token;
          } else
            beginSeek(value, token);
          if (audioBlockedInBatch) {
            blockedGenerationInBatch = token;
          }
          break;
        case 3:
          rate = (float)value;
          if (ready && playing)
            player.setPlaybackParams(new PlaybackParams().setSpeed(rate));
          break;
        case 4:
          volume = (Double.isFinite(value) && value > 0.0) ? (float)value : 0f;
          if (!(volume > 0f)) {
            releaseFocus();
            player.setVolume(0f, 0f);
          } else if (!wantsPlay || acquireFocus(false)) {
            player.setVolume(volume, volume);
          } else {
            wantsPlay = false;
            if (ready)
              player.pause();
            playing = false;
            audioBlockedInBatch = true;
            blockedGenerationInBatch = generation;
          }
          break;
        default:
          throw new IllegalArgumentException("unknown video command");
        }
        if (afterEachAction != null)
          afterEachAction.run();
      }
      if (audioBlockedInBatch) {
        playBlockedGeneration.set(blockedGenerationInBatch);
      }
      notifyStateChanged();
    } catch (Exception e) {
      fail(e.toString());
    }
  }
  public void setAudioPolicy(int policy) {
    if (closed)
      return;
    if (handler != null) {
      handler.post(() -> applyAudioPolicy(policy));
    } else {
      applyAudioPolicy(policy);
    }
  }

  void applyAudioPolicy(int policy) {
    if (closed || failure != null)
      return;
    audioPolicy = policy;
    int targetKind = focusRequestKindForPolicy(audioPolicy, volume);
    if (targetKind == 0) {
      releaseFocus();
    } else if (wantsPlay && ready && !seeking && !interrupted) {
      if (!ownsFocus || ownedFocusKind != targetKind) {
        if (!acquireFocus(true)) {
          player.pause();
          playing = false;
        }
      }
    } else if (ownsFocus && ownedFocusKind != targetKind && !interrupted) {
      releaseFocus();
    }
    notifyStateChanged();
  }

  /**
   * Decodes frame 0 while paused when `poster=` is omitted and `prepareAsync()`
   * did not already push an initial frame to `ImageReader` (UNIV-8051).
   */
  public void requestPausedFirstFrame() {
    if (closed || failure != null)
      return;
    pausedFirstFramePending = true;
    if (handler != null) {
      if (!handler.post(this::applyRequestPausedFirstFrame)) {
        pausedFirstFramePending = false;
      }
    } else {
      applyRequestPausedFirstFrame();
    }
  }

  void applyRequestPausedFirstFrame() {
    try {
      if (closed || failure != null || !ready || seeking || playing || wantsPlay)
        return;
      synchronized (this) {
        if (latest != null)
          return;
      }
      beginSeek(0.0, generation);
    } catch (Exception e) {
      fail(e.toString());
    } finally {
      pausedFirstFramePending = false;
    }
  }

  @SuppressWarnings("deprecation")
  private boolean acquireFocus() {
    return acquireFocus(true);
  }
  @SuppressWarnings("deprecation")
  private boolean acquireFocus(boolean publishBlocked) {
    int kind = focusRequestKindForPolicy(audioPolicy, volume);
    if (kind == 0) {
      releaseFocus();
      return true;
    }
    if (ownsFocus && ownedFocusKind == kind)
      return true;
    if (ownsFocus)
      releaseFocus();
    ownsFocus = audio != null &&
                audio.requestAudioFocus(focusListener,
                                        AudioManager.STREAM_MUSIC, kind) ==
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    ownedFocusKind = ownsFocus ? kind : 0;
    if (!ownsFocus) {
      wantsPlay = false;
      if (publishBlocked) {
        playBlockedGeneration.set(generation);
      }
    }
    return ownsFocus;
  }
  @SuppressWarnings("deprecation")
  private void releaseFocus() {
    if (ownsFocus) {
      if (audio != null) {
        audio.abandonAudioFocus(focusListener);
      }
      ownsFocus = false;
      ownedFocusKind = 0;
    }
  }
  boolean ownsAudioFocusForTesting() { return ownsFocus; }
  int ownedFocusKindForTesting() { return ownedFocusKind; }
  void setEndedForTesting(boolean value) { ended = value; }
  void setInterruptedForTesting(boolean value) { interrupted = value; }
  boolean pausedFirstFramePendingForTesting() { return pausedFirstFramePending; }
  public boolean interrupted() { return interrupted; }
  public boolean takeInterruptionEnded() { return interruptionEnded.getAndSet(false); }
  public boolean takePermanentLoss() { return permanentLoss.getAndSet(false); }
  public long takePlayBlockedGeneration() { return playBlockedGeneration.getAndSet(-1L); }
  public boolean takePlayBlocked() { return takePlayBlockedGeneration() >= 0L; }
  private void beginSeek(double seconds, long token) {
    if ((Double.isNaN(seconds) || Double.isInfinite(seconds)) || seconds < 0)
      throw new IllegalArgumentException("invalid seek");
    seeking = true;
    if (latchedDuringSeek != null) {
      latchedDuringSeek.close();
      latchedDuringSeek = null;
    }
    if (latchedBeforeReady != null) {
      latchedBeforeReady.close();
      latchedBeforeReady = null;
    }
    generation = token;
    // MediaPlayer can finish a paused seek to duration without producing an
    // image. Seek to the final video sample when the requested time is later
    // and no audio runs past the video (see seekLimitSeconds).
    double target = Double.isNaN(lastVideoSampleSeconds)
                        ? seconds : Math.min(seconds, lastVideoSampleSeconds);
    if (android.os.Build.VERSION.SDK_INT >= 26)
      player.seekTo((long)(target * 1000), MediaPlayer.SEEK_CLOSEST);
    else
      player.seekTo((int)Math.min(Integer.MAX_VALUE, target * 1000));
  }
  private void fail(String message) {
    invalidateClock();
    failure = message;
    playing = false;
    if (player != null) {
      try {
        player.pause();
      } catch (Exception ignored) {
      }
    }
    notifyStateChanged();
  }
  public long generation() { return generation; }
  public boolean isSeeking() {
    return seeking || queuedSeek >= 0 || pausedFirstFramePending || pendingSeekActions.get() > 0;
  }
  public boolean ready() { return ready; }
  public boolean playing() { return playing; }
  public boolean ended() { return ended; }
  public String failure() { return failure; }
  public double duration() { return duration; }
  public synchronized Frame takeFrame() {
    Frame frame = latest;
    latest = null;
    return frame;
  }
  public static final class DecoderInfo {
    public final String name;
    // 0 unknown, 1 reported hardware, 2 reported software.
    public final int acceleration;
    // Advisory API value, not an admission limit or observed concurrent capacity.
    public final int advertisedMaxInstances;
    DecoderInfo(String name, int acceleration, int advertisedMaxInstances) {
      this.name = name;
      this.acceleration = acceleration;
      this.advertisedMaxInstances = advertisedMaxInstances;
    }
  }
  private volatile DecoderInfo decoderInfo;
  private long nextDecoderInfoProbe;
  public DecoderInfo decoderInfo() { return closed ? null : decoderInfo; }
  private void observeDecoderInfo() {
    if (android.os.Build.VERSION.SDK_INT < 26 || decoderInfo != null || player == null) return;
    long now = android.os.SystemClock.elapsedRealtime();
    if (now < nextDecoderInfoProbe) return;
    nextDecoderInfoProbe = now + 1000;
    try {
      android.os.PersistableBundle metrics = player.getMetrics();
      if (metrics == null) return;
      String name = metrics.getString(MediaPlayer.MetricsConstants.CODEC_VIDEO);
      String mime = metrics.getString(MediaPlayer.MetricsConstants.MIME_TYPE_VIDEO);
      if (name == null || name.isEmpty()) return;
      int acceleration = 0, instances = 0;
      for (android.media.MediaCodecInfo info :
           new android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).getCodecInfos()) {
        if (info.isEncoder() || !info.getName().equals(name)) continue;
        if (android.os.Build.VERSION.SDK_INT >= 29) {
          if (info.isSoftwareOnly()) acceleration = 2;
          else if (info.isHardwareAccelerated()) acceleration = 1;
        }
        if (mime != null) {
          try { instances = Math.max(0, info.getCapabilitiesForType(mime).getMaxSupportedInstances()); }
          catch (IllegalArgumentException ignored) { /* Codec identity remains useful. */ }
        }
        break;
      }
      decoderInfo = new DecoderInfo(name, acceleration, instances);
    } catch (RuntimeException ignored) {
      // Optional diagnostics must not fail otherwise valid playback. Retry boundedly.
    }
  }
  private static final class CloseAttempt {
    final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
    RuntimeException failure;
  }
  private CloseAttempt closeAttempt;
  private VideoResourceCleanup cleanup;
  private long cleanupRetryMillis = 1000;
  private boolean resourcesReleased;
  private final java.util.List<Runnable> releaseCallbacks = new java.util.ArrayList<>();

  /** Completion means media and image resources were released, not merely that close was requested. */
  public void whenReleased(Runnable callback) {
    synchronized (this) {
      if (!resourcesReleased) {
        releaseCallbacks.add(callback);
        return;
      }
    }
    callback.run();
  }

  private void notifyReleased() {
    java.util.List<Runnable> callbacks;
    synchronized (this) {
      resourcesReleased = true;
      callbacks = new java.util.ArrayList<>(releaseCallbacks);
      releaseCallbacks.clear();
    }
    for (Runnable callback : callbacks) {
      try {
        callback.run();
      } catch (RuntimeException error) {
        ai.nuxie.sdk.logging.NuxieLog.INSTANCE.w("Nuxie", "Video retirement callback failed", error,
            new ai.nuxie.sdk.logging.NuxieLogger.Field[0]);
      }
    }
  }

  private VideoResourceCleanup cleanupSteps() {
    return new VideoResourceCleanup(
        () -> {
          if (routeReceiverRegistered) {
            application.unregisterReceiver(routeReceiver);
            routeReceiverRegistered = false;
          }
        },
        this::releaseFocus,
        () -> { if (player != null) { player.release(); player = null; } },
        () -> {
          if (latchedDuringSeek != null) { latchedDuringSeek.close(); latchedDuringSeek = null; }
          if (latchedBeforeReady != null) { latchedBeforeReady.close(); latchedBeforeReady = null; }
        },
        // The runtime closes each frame as soon as it has presented it.
        () -> { if (reader != null) { reader.close(); reader = null; } });
  }

  public void close() {
    if (Thread.currentThread() == thread)
      throw new IllegalStateException("video decoder cannot synchronously close its own worker");
    final CloseAttempt attempt;
    synchronized (this) {
      if (resourcesReleased) return;
      if (!closed) {
        closed = true;
        invalidateClock();
        if (latest != null)
          latest.close();
        latest = null;
      }
      if (closeAttempt == null || closeAttempt.done.getCount() == 0) {
        closeAttempt = new CloseAttempt();
        final CloseAttempt scheduled = closeAttempt;
        if (!handler.post(() -> finishCleanup(scheduled))) {
          scheduled.failure = new IllegalStateException("video teardown worker unavailable");
          scheduled.done.countDown();
        }
      }
      attempt = closeAttempt;
    }
    try {
      if (!attempt.done.await(2, java.util.concurrent.TimeUnit.SECONDS))
        throw new IllegalStateException("video decoder teardown timed out");
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while closing video decoder", error);
    }
    if (attempt.failure != null)
      throw new IllegalStateException("video decoder teardown failed", attempt.failure);
  }

  private void finishCleanup(CloseAttempt attempt) {
    try {
      if (cleanup == null) cleanup = cleanupSteps();
      attempt.failure = cleanup.release();
      if (attempt.failure == null) {
        thread.quitSafely();
        notifyReleased();
      } else {
        // A screen may already have dropped its reference after asynchronous
        // retirement. Retain this owner until failed releases eventually finish.
        long delay = cleanupRetryMillis;
        cleanupRetryMillis = Math.min(30_000, cleanupRetryMillis * 2);
        handler.postDelayed(() -> {
          final CloseAttempt retry;
          synchronized (this) {
            if (resourcesReleased || closeAttempt != attempt) return;
            retry = new CloseAttempt();
            closeAttempt = retry;
          }
          finishCleanup(retry);
        }, delay);
      }
    } finally { attempt.done.countDown(); }
  }
}
