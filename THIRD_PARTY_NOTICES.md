# Third-party licensing notes

DexAdvanced's original source code is licensed under GPL-3.0-only as described in [README.md](README.md) and [LICENSE](LICENSE). This license grant applies only to material for which the project copyright holder has the necessary rights. It does not replace existing third-party copyright notices or license terms.

## Identified third-party components

| Component | License / terms | Notes |
| --- | --- | --- |
| Gradle Wrapper | Apache-2.0 | Preserve the original notices in `gradlew` and `gradlew.bat` and the wrapper's license terms. |
| Shizuku API | Apache-2.0 | [Upstream license](https://github.com/RikkaApps/Shizuku-API/blob/master/LICENSE); also see [DeX Web research notes](dexweb/RESEARCH.md). |
| AndroidX, Jetpack Compose, Kotlin, Kotlin coroutines and Material Components | Generally Apache-2.0 | Refer to the exact dependency artifacts for their notices and any additional terms. |
| UVC Camera library (`org.uvccamera:lib:0.0.13`) | Apache-2.0 (published artifact metadata) | [Maven Central](https://central.sonatype.com/artifact/org.uvccamera/lib/0.0.13). Preserve the upstream and bundled native-component notices; verify their terms for redistributed binaries. |
| Samsung S Pen Remote SDK (`sdk-v1.0.0.jar`, `spenremote-v1.0.1.jar`) | Samsung's applicable SDK license | [Samsung SDK download](https://developer.samsung.com/galaxy-spen-remote/download.html) and [Samsung developer EULA](https://developer.samsung.com/end-user-license?location=global). Not relicensed under GPL by DexAdvanced. |

The existing [Apache-2.0 license text](dexweb/licenses/Apache-2.0.txt) remains in the repository. The [DeX Web research notes](dexweb/RESEARCH.md) identify other projects consulted for technical research; they retain their own licensing and attribution.

## Binary distribution

This document is a preliminary inventory, not a complete software bill of materials or a legal clearance for any existing or future APK. Before redistributing binaries under GPL-3.0, review all direct, transitive, vendored and native dependencies, preserve applicable license texts and notices, and provide the required corresponding source for the covered release. In particular, verify the applicable S Pen SDK terms and permission to distribute any build containing it, and resolve any GPL compatibility issues before claiming that such a build complies with GPL-3.0. No additional GPL linking exception or permission to redistribute Samsung's SDK is granted by this document.

Samsung and Samsung DeX are names associated with their respective owners. The project is not an official Samsung product.
