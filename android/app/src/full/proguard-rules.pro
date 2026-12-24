# GeckoLoginBridge references this class by name.
-keep class com.tangbao.speaker.ui.settings.GeckoLoginSupport { public static *; }

# SnakeYAML's desktop JavaBeans introspection is unavailable on Android.
# Limit this to the five desktop types reported by R8 for Full.
-dontwarn java.beans.BeanInfo
-dontwarn java.beans.FeatureDescriptor
-dontwarn java.beans.IntrospectionException
-dontwarn java.beans.Introspector
-dontwarn java.beans.PropertyDescriptor
