# Only for the minified end-to-end build (-Psqlchain.e2e.minified=true, android/e2e.sh), on top of
# what staging and release use. The test APK runs in the app's process and calls code in the app
# that the app may not call itself; R8 would remove it. Kept from removal here, still renamed: R8
# also runs on the test APK, which calls the app's code by its new names.
#
# The tests drive the other side of a chat with the core library, and clear and read the app's
# stores.
-keep,allowobfuscation class org.sqlchain.core.** { *; }
-keep,allowobfuscation class org.sqlchain.messenger.SecretStore { *; }
-keep,allowobfuscation class org.sqlchain.messenger.LocalStore { *; }

# The libraries the app shares with the test libraries (the runner, Compose's test rules) are in
# the app only, and those call deep into them: Kotlin, coroutines, AndroidX and Compose. The app's
# own code, BouncyCastle and the QR library are still shrunk as in staging and release.
-keep,allowobfuscation class kotlin.** { *; }
-keep,allowobfuscation class kotlinx.** { *; }
-keep,allowobfuscation class androidx.** { *; }

# The app's state lives as long as its process, across tests: they forget it as the user would.
-keep,allowobfuscation class org.sqlchain.messenger.MessengerApp { *; }
-keep,allowobfuscation class org.sqlchain.messenger.MessengerAppKt { *; }
-keep,allowobfuscation class org.sqlchain.messenger.AppViewModel { *; }
