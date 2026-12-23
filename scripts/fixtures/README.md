# Test fixture scripts

## F5 Journey test signatures

Run `node scripts/fixtures/sign-f5-journey-tests.mjs` from the SDK root to re-sign the two test-only F5 Journey routes. The script reads the pinned F5 release and the existing rendered-input test identity, retaining the published render, response tables and native policy. It writes only public key, descriptor hashes and signatures to `nuxie-android/src/androidTest/assets/f5-journey-signatures.json`; the generated private key is never saved. These signatures avoid AndroidKeyStore's large-message signing refusal. The device test requires an exact descriptor hash match and still uses the production signature verifier. This does not republish or modify the shared fixture bytes.
