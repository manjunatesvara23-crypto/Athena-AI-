package app.deskmind

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SamplerConfig
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

fun interface Emitter { fun emit(id: String, type: String, data: String) }

/** Runs a .litertlm model on the phone. All engine work happens on one thread. */
class LocalLlm(private val context: Context, private val out: Emitter) {
    private val worker = Executors.newSingleThreadExecutor()
    private val cancelled: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val lock = Any()
    private var engine: Engine? = null
    private var loaded = ""
    private var activeId: String? = null
    private var active: Conversation? = null

    fun generate(id: String, path: String, system: String, messages: String, temperature: Double, gpu: Boolean) {
        worker.execute {
            try {
                if (id in cancelled) return@execute
                val list = JSONArray(messages)
                val all = (0 until list.length()).map { list.getJSONObject(it) }
                val history = all.dropLast(1).map {
                    if (it.getString("role") == "assistant") Message.model(it.getString("content"))
                    else Message.user(it.getString("content"))
                }
                val conversation = load(path, gpu).createConversation(
                    ConversationConfig(
                        systemInstruction = Contents.of(system),
                        initialMessages = history,
                        samplerConfig = SamplerConfig(topK = 40, topP = 0.95, temperature = temperature)
                    )
                )
                synchronized(lock) { activeId = id; active = conversation }
                try {
                    if (id !in cancelled) runBlocking {
                        conversation.sendMessageAsync(all.last().getString("content"))
                            .collect { out.emit(id, "data", it.toString()) }
                    }
                    out.emit(id, "end", "")
                } finally {
                    synchronized(lock) { activeId = null; active = null }
                    conversation.close()
                }
            } catch (e: Throwable) {
                out.emit(id, "error", "On-device model failed: " + (e.message ?: e.javaClass.simpleName))
            } finally {
                cancelled.remove(id)
            }
        }
    }

    private fun load(path: String, gpu: Boolean): Engine {
        val key = "$path|$gpu"
        engine?.let { if (loaded == key) return it }
        release()
        fun start(backend: Backend): Engine {
            val e = Engine(EngineConfig(modelPath = path, backend = backend, cacheDir = context.cacheDir.path))
            e.initialize()
            return e
        }
        val e = if (gpu) try { start(Backend.GPU()) } catch (t: Throwable) { start(Backend.CPU()) } else start(Backend.CPU())
        engine = e
        loaded = key
        return e
    }

    private fun release() {
        engine?.close()
        engine = null
        loaded = ""
    }

    fun cancel(id: String) {
        cancelled.add(id)
        synchronized(lock) { if (activeId == id) active?.cancelProcess() }
    }

    fun unload() { worker.execute { release() } }

    fun close() {
        synchronized(lock) { active?.cancelProcess() }
        worker.execute { release() }
        worker.shutdown()
    }
}
