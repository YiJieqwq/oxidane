package io.hydrion.hub.model

import org.robolectric.config.AndroidConfigurer
import org.robolectric.internal.bytecode.InstrumentationConfiguration
import org.robolectric.internal.bytecode.Interceptors
import org.robolectric.internal.bytecode.ShadowProviders

/** The JVM loads a native library once. Share only the stateless JNI bridge
 * between Robolectric sandboxes, including native graphics and SQLite. */
class ProjectNativeConfigurer(providers: ShadowProviders) : AndroidConfigurer(providers) {
    override fun configure(builder: InstrumentationConfiguration.Builder, interceptors: Interceptors) {
        super.configure(builder, interceptors)
        builder.doNotAcquireClass(ProjectNative::class.java)
    }
}
