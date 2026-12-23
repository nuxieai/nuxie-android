package ai.nuxie.example;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;
import ai.nuxie.sdk.runtime.NuxieRuntimeBridge;
import ai.nuxie.sdk.runtime.*;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Opt-in release/R8 qualification; absent from ordinary example variants. */
public final class FontFallbackQualificationActivity extends Activity {
  @Override public void onCreate(Bundle state) {
    super.onCreate(state);
    if (!NuxieRuntimeBridge.INSTANCE.isAvailable()) throw new AssertionError("Runtime unavailable");
    SystemFontFallback.INSTANCE.setSelectionObserver$nuxie_android_release((scalar, face) -> {
      throw new AssertionError("Release observer must be inert");
    });
    if (SystemFontFallback.INSTANCE.getSelectionObserver$nuxie_android_release() != null)
      throw new AssertionError("Release observer was installed");
    if (android.os.Build.VERSION.SDK_INT >= 26) qualifyPublishedColorEmoji();
    // Registration resolves the kept static callback from JNI_OnLoad. A direct
    // call also verifies that all native acquisition names survive shrinking.
    for (int scalar : new int[] { 0x65e5, 0x645, 0x5e9, 0x928, 0x25b7, 0x1f600 }) {
      if (SystemFontFallback.request(scalar, 0, 400) == 0) throw new AssertionError("Missing " + scalar);
    }
    if (SystemFontFallback.INSTANCE.requestFromNativeThreadForTesting(0x65e5, 0, 400) != 0)
      throw new AssertionError("Release instrumentation must be inert");
    SystemFontFallback.INSTANCE.suppressForTesting(true);
    if (SystemFontFallback.request(0x65e5, 3, 700) == 0) throw new AssertionError("Release suppression must be inert");
    android.util.Log.i("NuxieFontR8", "PASS: covering fonts, kept JNI callback, inert release instrumentation");
    TextView text = new TextView(this);
    text.setText("R8 font fallback qualification: PASS");
    setContentView(text);
  }

  private byte[] asset(String name) {
    try (InputStream stream = getAssets().open(name);
         ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
      byte[] buffer = new byte[4096];
      int count;
      while ((count = stream.read(buffer)) != -1) bytes.write(buffer, 0, count);
      return bytes.toByteArray();
    } catch (java.io.IOException error) { throw new AssertionError(error); }
  }

  private void qualifyPublishedColorEmoji() {
    NuxieRuntime runtime = NuxieRuntime.Companion.getShared();
    NuxieAndroidVulkanRenderer renderer = runtime.newAndroidVulkanRenderer(390, 200, null);
    if (renderer == null) throw new AssertionError("Vulkan renderer unavailable");
    try {
      NuxieRuntimeFile file = runtime.newEmptyFile(renderer, 390f, 200f);
      if (file == null) throw new AssertionError("Empty surface file creation failed");
      try {
        file.registerFont("Latin", asset("ordinary-latin.ttf"));
        NuxieRuntimeArtboard artboard = file.newArtboard(null);
        if (artboard == null) throw new AssertionError("Default artboard creation failed");
        try {
          NuxieRuntimePlayer player = artboard.newPlayer(null);
          if (player == null) throw new AssertionError("Default player creation failed");
          try {
            player.installOneShotSceneCommands(buildEmojiCommands(runtime.sceneCommandSchemaDigest()));
            player.setLayoutSize(390f, 200f);
            player.step(0.0);
            byte[] pixels = renderer.renderToCpuFrame(player, 0xff000000, 1f).getRgba();
            int color = 0;
            for (int y = 0; y < 200; y++) for (int x = 0; x < 390; x++) {
              int at = (y * 390 + x) * 4;
              int r = pixels[at] & 255, g = pixels[at + 1] & 255, b = pixels[at + 2] & 255;
              int max = Math.max(r, Math.max(g, b)), min = Math.min(r, Math.min(g, b));
              if (max > 100 && max - min > 40) color++;
            }
            if (color <= 100) throw new AssertionError("R8 published emoji must draw color ink: " + color);
            android.util.Log.i("NuxieFontR8", "Published runtime C callback: color pixels=" + color);
          } finally { player.close(); }
        } finally { artboard.close(); }
      } finally { file.close(); }
    } finally { renderer.close(); }
  }

  private static byte[] buildEmojiCommands(long schemaDigest) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(512);
    putU32(out, 0x4243584E); // NXCB
    putU16(out, 1);
    putU16(out, 0);
    putU64(out, 0L);
    putU64(out, schemaDigest);

    // 1: LayoutComponent attached to root artboard Loaded(0)
    writeCreate(out, 1L, 409, 1, 0L);
    // 2: LayoutCssStyle (390x200 px)
    writeCreate(out, 2L, 61000, 2, 1L);
    writeSetU32(out, 2L, 61000, 2, 1);
    writeSetU32(out, 2L, 61021, 2, 1);
    writeSetU32(out, 2L, 61022, 1, Float.floatToRawIntBits(390f));
    writeSetU32(out, 2L, 61024, 2, 1);
    writeSetU32(out, 2L, 61025, 1, Float.floatToRawIntBits(200f));
    // 3: Text -> 4: TextStyle (Latin, 64px) -> 5: Fill -> 6: SolidColor (white)
    writeCreate(out, 3L, 134, 2, 1L);
    writeCreate(out, 4L, 573, 2, 3L);
    writeSetU32(out, 4L, 274, 1, Float.floatToRawIntBits(64f));
    writeSetBytes(out, 4L, 279, 8, "Latin".getBytes(StandardCharsets.UTF_8));
    writeCreate(out, 5L, 20, 2, 4L);
    writeCreate(out, 6L, 18, 2, 5L);
    writeSetU32(out, 6L, 37, 4, 0xFFFFFFFF);
    // 7: TextValueRun ("😀") styled by 4
    writeCreate(out, 7L, 135, 2, 3L);
    writeSetId(out, 7L, 272, 4L);
    writeSetBytes(out, 7L, 268, 5, "\uD83D\uDE00".getBytes(StandardCharsets.UTF_8));

    byte[] result = out.toByteArray();
    long totalLen = result.length;
    for (int i = 0; i < 8; i++) result[8 + i] = (byte) ((totalLen >>> (8 * i)) & 0xFFL);
    return result;
  }

  private static void writeCreate(ByteArrayOutputStream out, long id, int type, int parentKind, long parentVal) {
    ByteArrayOutputStream body = new ByteArrayOutputStream(40);
    putU64(body, id);
    putU16(body, type);
    putU16(body, 0);
    putU32(body, parentKind);
    putU64(body, parentVal);
    putU32(body, 0);
    putU64(body, 0L);
    writeRecord(out, 1, body.toByteArray());
  }

  private static void writeSetU32(ByteArrayOutputStream out, long id, int prop, int valueKind, int raw) {
    ByteArrayOutputStream body = new ByteArrayOutputStream(24);
    putU32(body, 2);
    putU64(body, id);
    putU16(body, prop);
    body.write(valueKind & 0xFF);
    body.write(0);
    putU32(body, raw);
    writeRecord(out, 2, body.toByteArray());
  }

  private static void writeSetId(ByteArrayOutputStream out, long id, int prop, long targetId) {
    ByteArrayOutputStream body = new ByteArrayOutputStream(32);
    putU32(body, 2);
    putU64(body, id);
    putU16(body, prop);
    body.write(7);
    body.write(0);
    putU32(body, 2);
    putU64(body, targetId);
    writeRecord(out, 2, body.toByteArray());
  }

  private static void writeSetBytes(ByteArrayOutputStream out, long id, int prop, int valueKind, byte[] data) {
    ByteArrayOutputStream body = new ByteArrayOutputStream(32 + data.length);
    putU32(body, 2);
    putU64(body, id);
    putU16(body, prop);
    body.write(valueKind & 0xFF);
    body.write(0);
    putU32(body, data.length);
    body.write(data, 0, data.length);
    int pad = (4 - (data.length % 4)) % 4;
    for (int i = 0; i < pad; i++) body.write(0);
    writeRecord(out, 2, body.toByteArray());
  }

  private static void writeRecord(ByteArrayOutputStream out, int tag, byte[] payload) {
    putU16(out, tag);
    putU16(out, 0);
    putU32(out, 8 + payload.length);
    out.write(payload, 0, payload.length);
  }

  private static void putU16(ByteArrayOutputStream out, int v) {
    out.write(v & 0xFF);
    out.write((v >>> 8) & 0xFF);
  }

  private static void putU32(ByteArrayOutputStream out, int v) {
    out.write(v & 0xFF);
    out.write((v >>> 8) & 0xFF);
    out.write((v >>> 16) & 0xFF);
    out.write((v >>> 24) & 0xFF);
  }

  private static void putU64(ByteArrayOutputStream out, long v) {
    putU32(out, (int) (v & 0xFFFFFFFFL));
    putU32(out, (int) ((v >>> 32) & 0xFFFFFFFFL));
  }
}
