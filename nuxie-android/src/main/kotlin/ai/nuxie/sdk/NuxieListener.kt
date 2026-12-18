package ai.nuxie.sdk

import ai.nuxie.sdk.features.FeatureAccess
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
}
