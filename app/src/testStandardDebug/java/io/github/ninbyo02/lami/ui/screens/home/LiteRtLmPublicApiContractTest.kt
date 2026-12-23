package io.github.ninbyo02.lami.ui.screens.home

import kotlinx.coroutines.flow.Flow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/** Required public Java/Kotlin API of the LiteRT-LM AAR resolved for Standard Debug. */
class LiteRtLmPublicApiContractTest {
    @Test
    fun `standard public backend and engine API is available with the required signatures`() {
        assertRequiredPublicApi(javaClass.classLoader!!)
    }

    @Test
    fun `missing required GPU backend class fails the public API check`() {
        val missingClass = "$LITERT_LM_PACKAGE.Backend\$GPU"
        val withoutGpu = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name == missingClass) throw ClassNotFoundException(name)
                return super.loadClass(name, resolve)
            }
        }

        val failure = assertThrows(ClassNotFoundException::class.java) {
            assertRequiredPublicApi(withoutGpu)
        }
        assertEquals(missingClass, failure.message)
    }

    private fun assertRequiredPublicApi(loader: ClassLoader) {
        val backend = requiredClass(loader, "Backend")
        val backendName = backend.getMethod("getName")
        assertEquals(String::class.java, backendName.returnType)
        val backends = listOf("CPU", "GPU", "NPU").associateWith { name ->
            val type = requiredClass(loader, "Backend\$$name")
            assertTrue("$name must extend Backend", backend.isAssignableFrom(type))
            type.getConstructor().newInstance().also { instance ->
                assertEquals(name, backendName.invoke(instance))
            }
        }
        requiredClass(loader, "Backend\$CPU").getConstructor(Int::class.javaObjectType)
        requiredClass(loader, "Backend\$NPU").getConstructor(String::class.java)

        val engineConfig = requiredClass(loader, "EngineConfig")
        // Standard resolves LiteRT-LM 0.11.0, whose public configuration includes maxNumImages.
        val config = engineConfig.getConstructor(
            String::class.java,
            backend,
            backend,
            backend,
            Int::class.javaObjectType,
            Int::class.javaObjectType,
            String::class.java,
        ).newInstance("/models/gemma.litertlm", backends.getValue("GPU"), null, null, 512, null, "/cache")
        assertSame(backends.getValue("GPU"), engineConfig.getMethod("getBackend").invoke(config))
        assertEquals("/models/gemma.litertlm", engineConfig.getMethod("getModelPath").invoke(config))
        assertEquals(512, engineConfig.getMethod("getMaxNumTokens").invoke(config))
        assertEquals("/cache", engineConfig.getMethod("getCacheDir").invoke(config))
        assertMethod(engineConfig, "getBackend", backend)
        assertMethod(engineConfig, "getModelPath", String::class.java)
        assertMethod(engineConfig, "getMaxNumTokens", Int::class.javaObjectType)
        assertMethod(engineConfig, "getCacheDir", String::class.java)

        val engine = requiredClass(loader, "Engine")
        val conversationConfig = requiredClass(loader, "ConversationConfig")
        val conversation = requiredClass(loader, "Conversation")
        val contents = requiredClass(loader, "Contents")
        engine.getConstructor(engineConfig)
        assertMethod(engine, "initialize", Void.TYPE)
        assertMethod(engine, "isInitialized", Boolean::class.javaPrimitiveType!!)
        assertMethod(engine, "createConversation", conversation, conversationConfig)
        assertMethod(engine, "close", Void.TYPE)
        assertMethod(conversation, "sendMessageAsync", Flow::class.java, String::class.java, Map::class.java)
        assertMethod(conversation, "sendMessageAsync", Flow::class.java, contents, Map::class.java)
        assertMethod(conversation, "cancelProcess", Void.TYPE)
        assertMethod(conversation, "close", Void.TYPE)
    }

    private fun requiredClass(loader: ClassLoader, name: String): Class<*> =
        Class.forName("$LITERT_LM_PACKAGE.$name", false, loader).also { type ->
            assertTrue("Required class is not public: ${type.name}", Modifier.isPublic(type.modifiers))
        }

    private fun assertMethod(owner: Class<*>, name: String, result: Class<*>, vararg parameters: Class<*>) {
        val method = owner.getMethod(name, *parameters)
        assertEquals("${owner.name}.$name return type", result, method.returnType)
        assertTrue("${owner.name}.$name must be an instance method", !Modifier.isStatic(method.modifiers))
    }

    private companion object {
        const val LITERT_LM_PACKAGE = "com.google.ai.edge.litertlm"
    }
}
