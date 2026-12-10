# The test APK of the minified end-to-end build (-Psqlchain.e2e.minified=true): R8 runs on it too,
# so that it calls the app's code by its new names. Error Prone's annotations, from the test
# libraries, name a JDK class that Android does not have.
-dontwarn javax.lang.model.element.Modifier
