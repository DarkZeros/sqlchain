# R8 rules for the release and staging builds (and the minified end-to-end build), on top of
# proguard-android-optimize.txt and the rules the libraries ship.
#
# The app needs none of its own so far: no reflection, no class names in strings. The JSON is
# org.json read and written by hand, the crypto calls BouncyCastle's classes directly (no JCA
# provider), and the core's resources (inbox.sql, the BIP39 word list) are loaded by absolute
# path, so renamed classes still find them. android/e2e.sh runs the app's tests on a minified
# build: a rule missing here shows up there.
