package app.iduanju.core.plugin

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

/** U1: iOS PluginStore.recordOutcome (STV/Plugins/PluginStore.swift:316-330) — 3 consecutive
 * E_TIMEOUT/E_MEMORY outcomes disable the plugin; any other outcome resets the count. */
class PluginFailureTrackerTest {

    @Test fun threeConsecutiveTimeoutsDisable() {
        val t = PluginFailureTracker()
        assertFalse(t.record(PluginException("E_TIMEOUT", "5s")))
        assertFalse(t.record(PluginException("E_TIMEOUT", "5s")))
        assertEquals(2, t.failures)
        assertTrue(t.record(PluginException("E_TIMEOUT", "5s")))
        assertEquals(3, t.failures)
        assertTrue(t.disabled)
    }

    @Test fun memoryCountsAndOtherOutcomesReset() {
        val t = PluginFailureTracker()
        t.record(PluginException("E_TIMEOUT", "x"))
        t.record(PluginException("E_MEMORY", "节点太多"))
        assertEquals(2, t.failures)
        // A non-watchdog error resets the streak, like iOS recordOutcome's else branch.
        assertFalse(t.record(PluginException("E_INTERNAL", "boom")))
        assertEquals(0, t.failures)
        // A success also resets.
        t.record(PluginException("E_TIMEOUT", "x"))
        assertFalse(t.record(null))
        assertEquals(0, t.failures)
    }

    @Test fun seededTrackerResumesPersistedCount() {
        val t = PluginFailureTracker(initialFailures = 2)
        assertTrue(t.record(PluginException("E_MEMORY", "节点太多")))
        assertEquals(3, t.failures)
        assertTrue(t.disabled)
    }

    /** Engine whose only plugin call blocks forever, so [PluginInstance.call] times out. */
    private class BlockingEngine : PluginEngine {
        override fun install(hostRaw: (String, String) -> String?) {}
        override fun eval(src: String, name: String): Any? {
            if (src.startsWith("__idjCall(")) {
                try { Thread.sleep(30_000) } catch (_: InterruptedException) { }
                return null
            }
            return null
        }
        override fun close() {}
    }

    private fun instance(outcomes: MutableList<PluginException?>): PluginInstance {
        val manifestJSON = """{"schema":1,"id":"com.example.watchdog","name":"Watchdog","version":"1.0.0","author":{"name":"t"},
            "type":"video","adult":false,"minAppVersion":"1.0","entry":"main.js","permissions":{"http":["*.example.com"]},
            "capabilities":["home","detail","play"]}"""
        val bundle = PluginBundle.parse(
            JSONObject().put("manifest", JSONObject(manifestJSON))
                .put("files", JSONObject().put("main.js", "export default { home() {} }")).toString()
        )
        val dir = Files.createTempDirectory("plg-watchdog").toFile()
        return PluginInstance(bundle, PluginHost(bundle.manifest, dir), ::BlockingEngine,
            onOutcome = { outcomes += it })
    }

    @Test fun threeTimeoutsViaInstanceCallDisableSharedTracker() {
        val tracker = PluginFailureTracker()
        val outcomes = mutableListOf<PluginException?>()
        repeat(3) {
            val inst = instance(outcomes)
            try {
                inst.call("home", JSONObject(), timeout = 0.05)
                fail("expected E_TIMEOUT")
            } catch (e: PluginException) {
                assertEquals("E_TIMEOUT", e.code)
                tracker.record(e)
            } finally {
                inst.close()
            }
        }
        assertEquals(listOf("E_TIMEOUT", "E_TIMEOUT", "E_TIMEOUT"), outcomes.map { it?.code })
        assertEquals(3, tracker.failures)
        assertTrue(tracker.disabled)
    }

    @Test fun uncountedCallDoesNotReportOutcome() {
        val outcomes = mutableListOf<PluginException?>()
        val inst = instance(outcomes)
        try {
            inst.call("home", JSONObject(), timeout = 0.05, countWatchdog = false)
            fail("expected E_TIMEOUT")
        } catch (e: PluginException) {
            assertEquals("E_TIMEOUT", e.code)
        } finally {
            inst.close()
        }
        assertTrue("countWatchdog=false must not report the timeout", outcomes.isEmpty())
    }
}
