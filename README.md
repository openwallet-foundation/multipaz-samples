This repository contains samples for the [Multipaz SDK](https://github.com/openwallet-foundation/multipaz).

- [MultipazGettingStartedSample](MultipazGettingStartedSample/) contains a simple app that demonstrates the code snippets from the [developer documentation](https://developer.multipaz.org/docs). It runs on both Android and iOS.
- [MultipazWholesalePOS](MultipazWholesalePOS/) contains a point-of-sale terminal that takes payments from a Digital Payment Credential presented over ISO 18013-5 proximity (NFC or QR + BLE), settling them on a Multipaz records server. It runs on both Android and iOS, and ships with a small terminal backend.
- [MultipazCodelab](MultipazCodelab/) contains the Utopia Wholesale codelab: a [Holder](MultipazCodelab/Holder/) wallet app and a [LoyaltyReader](MultipazCodelab/LoyaltyReader/) proximity reader (a git submodule).
- [SimpleVerifierStandalone](SimpleVerifierStandalone/) contains a ISO/IEC 18013-5:2021 mdoc reader for Android using the multipaz-android-legacy library.
- [IsoMdocReaderLinux](IsoMdocReaderLinux/) contains a Linux Desktop (JVM) ISO mdoc age-verification reader using `multipaz-bthci` for BLE and an external USB-connected NFC reader (`NfcTagReaderUsb`).
- [SimpleIssuer](SimpleIssuer/) contains a minimal standalone JVM Ktor OpenID4VCI 1.0 issuer sample using `multipaz-issuer`, issuing ISO mDL and EU PID SD-JWT VC with Token Status List revocation.

This is not an official or supported Google product.
