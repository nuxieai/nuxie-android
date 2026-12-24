package ai.nuxie.sdk

import ai.nuxie.sdk.preview.PreviewSession
import ai.nuxie.sdk.webfunnel.WebClaimRedemptionResult

/** Outcome of routing an incoming URL or Activity [android.content.Intent] through [Nuxie.handleDeepLink] / [Nuxie.handleIntent]. */
sealed class NuxieDeepLinkResult {
    /** The link started or reconnected a Host-App [PreviewSession]. */
    data class Preview(val session: PreviewSession) : NuxieDeepLinkResult()

    /** The link redeemed a Web-to-App or Web Surface Session return claim token. */
    data class WebClaim(val result: WebClaimRedemptionResult) : NuxieDeepLinkResult()
}
