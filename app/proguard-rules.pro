# TDLib's Java API is called from its JNI layer by class and member name.
# Keep names and members stable so R8 cannot break native callbacks.
-keep class org.drinkless.tdlib.** { *; }
