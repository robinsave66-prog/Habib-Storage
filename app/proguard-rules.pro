# TDLib's Java API is called from its JNI layer by class and member name.
# Keep names and members stable so R8 cannot break native callbacks.
-keep class org.drinkless.tdlib.** { *; }

# Apache POI and Log4j reference optional desktop-only APIs and metadata that
# are not part of Android (AWT/ImageIO, OSGi, and compile-time annotations).
# The app uses POI only for legacy Office text extraction; it does not use
# desktop rendering, image, OSGi, or service-discovery features.
-dontwarn java.awt.**
-dontwarn javax.imageio.**
-dontwarn org.osgi.**
-dontwarn aQute.bnd.**
-dontwarn edu.umd.cs.findbugs.annotations.**
-dontwarn org.jspecify.annotations.**
