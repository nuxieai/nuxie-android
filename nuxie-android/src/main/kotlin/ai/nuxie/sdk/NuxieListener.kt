package ai.nuxie.sdk

import ai.nuxie.sdk.features.FeatureAccess
import ai.nuxie.sdk.preview.PreviewSessionState
import ai.nuxie.sdk.webfunnel.WebClaimRedemptionResult
import ai.nuxie.sdk.webfunnel.WebFunnelException

/** Listener for callbacks requested by the Nuxie SDK. */
fun interface NuxieListener {
    /** Called when an Experience's Run App Action step asks the host app to act. */
    fun onAppActionRequested(sdk: Nuxie, action: AppAction)

    /** Called for each changed Feature at the same mutation seam as [Nuxie.features]. */
    fun featureAccessDidChange(
        featureId: String,
        oldAccess: FeatureAccess?,
        newAccess: FeatureAccess,
    ) = Unit

    /** Called on the main thread when a Web-to-App or web session return claim token finishes redeeming. */
    fun onWebClaimRedeemed(
        sdk: Nuxie,
        result: WebClaimRedemptionResult,
    ) = Unit

    /** Called on the main thread when a Web-to-App or web session return claim token fails to redeem. */
    fun onWebClaimFailed(
        sdk: Nuxie,
        error: WebFunnelException,
    ) = Unit

    /** Called on the main thread whenever the `PreviewSession` lifecycle state transitions. */
    fun onPreviewSessionStateChanged(
        sdk: Nuxie,
        state: PreviewSessionState,
    ) = Unit

    /**
     * Called on the main thread when a W25 `show_experience` command arrives for a monotonic
     * [pushSeq] during an active `PreviewSession`.
     */
    fun onPreviewExperienceRequested(
        sdk: Nuxie,
        experienceId: String,
        pushSeq: Int,
    ) = Unit
}
