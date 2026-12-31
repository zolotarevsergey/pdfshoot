# OpenCV: нативний код шукає Java-класи й методи за іменами — R8 не має їх перейменовувати.
-keep class org.opencv.** { *; }

# Tesseract і Leptonica: нативний код створює їхні Java-об'єкти й читає поля за іменами.
-keep class com.googlecode.tesseract.android.** { *; }
-keep class com.googlecode.leptonica.android.** { *; }

# PdfBox: JPEG 2000 — окрема необов'язкова бібліотека; ми картинки в чужих PDF не перекодовуємо.
-dontwarn com.gemalto.jp2.**
