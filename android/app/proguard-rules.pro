# Pure platform Android Views + Kotlin stdlib only; no reflection frameworks.
-keepclassmembers class * extends android.appwidget.AppWidgetProvider {
    <init>(...);
}
