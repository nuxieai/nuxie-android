# Adapty Adapter Example

`NuxieAdaptyPurchaseDelegate` is maintained example source that bridges Nuxie Experiences to
Adapty (`io.adapty:android-sdk`) while keeping the core `nuxie-android` artifact free of
third-party billing dependencies.

## Configuration

```kotlin
val config = NuxieConfiguration("pk_live_...")
NuxieAdaptyPurchaseDelegate(
  currentActivity = { currentActivity },
  resolveProduct = { storeProduct ->
    selectAdaptyPaywallProduct(
      storeProductId = storeProduct.storeProductId,
      basePlanId = storeProduct.basePlanId,
      offerId = storeProduct.offerId,
      products = loadedAdaptyProducts,
    )
  },
).configure(config) // Sets APP_MANAGED + passiveStoreSync = true (pass false to opt out)
Nuxie.setup(applicationContext, config)
```

## Verification

```bash
./gradlew :example-adapty:test :example-adapty:lint verifyProviderBoundary
```
