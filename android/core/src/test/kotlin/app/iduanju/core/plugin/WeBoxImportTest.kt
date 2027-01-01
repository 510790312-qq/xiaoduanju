package app.iduanju.core.plugin

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WeBoxImportTest {
    private val sample = """
        WeBox.define({
         api:'1.1',id:'user.demo',name:'演示源',version:'2.0.0',requires:['crypto'],
         cache:{list:120},settings:{fields:[]},
         async filters(){return [{key:'category',label:'栏目',type:'select',default:'new',options:[{label:'最新',value:'new'}]}];},
         async list(ctx,req){return {items:[],nextCursor:null};},
         async search(ctx,req){return {items:[],nextCursor:null};},
         async detail(ctx,req){return {id:req.id,groups:[]};},
         async play(ctx,req){return {sources:[]};}
        });
        const seed = "https://api.example-site.com";
        const img = "img.example-cdn.net";
    """.trimIndent()

    @Test fun detectsAndConverts() {
        assertTrue(WeBoxImport.isWeBox(sample))
        assertFalse(WeBoxImport.isWeBox("""{"manifest":{}}"""))
        val bundle = PluginBundle.parse(WeBoxImport.bundle(sample))
        assertEquals("webox.user.demo", bundle.manifest.id)
        assertEquals("演示源", bundle.manifest.name)
        assertEquals("2.0.0", bundle.manifest.version)
        assertEquals(PluginType.video, bundle.manifest.type)
        assertFalse(bundle.manifest.adult)
        assertTrue(bundle.manifest.storage)
        assertTrue(bundle.manifest.httpDomains.contains("*.example-site.com"))
        assertTrue(bundle.manifest.httpDomains.contains("*.example-cdn.net"))
        assertTrue(bundle.source.contains("export default"))
        assertTrue(bundle.source.contains("WeBox.define"))
    }

    @Test fun adultFlagAndIdShapes() {
        val adult = sample.replace("version:'2.0.0'", "version:'2.0.0',adult:true")
        assertTrue(PluginBundle.parse(WeBoxImport.bundle(adult)).manifest.adult)
        assertEquals("com.example.site", WeBoxImport.pluginId("com.example.site", "x"))
        assertEquals("webox.src.demo", WeBoxImport.pluginId("demo", "x"))
        assertTrue(WeBoxImport.pluginId(null, "seed").startsWith("webox.src."))
    }

    @Test fun settingsFieldsExtractedAndAdapterSurface() {
        val src = sample.replace(
            "settings:{fields:[]}",
            "settings:{fields:[{key:'quality',label:'画质',type:'select',default:'auto'},{key:'token',label:'令牌',type:'password',default:''},{key:'bad-key!',label:'x',type:'text'}]}",
        )
        val bundle = PluginBundle.parse(WeBoxImport.bundle(src))
        assertEquals(2, bundle.manifest.settings.size)
        assertEquals("quality", bundle.manifest.settings[0].key)
        assertEquals("auto", bundle.manifest.settings[0].default)
        assertEquals("secret", bundle.manifest.settings[1].type)
        // Adapter surface: session namespace, capabilities, html, rsa, http options, poster
        // objects, memory-HLS manifest mapping, unsupported-source reasons, error codes.
        for (needle in listOf(
            "webox.session.", "capabilities", "memoryHls", "imageHeaders", "compute: false",
            "host.html.parse", "rsaEncrypt", "rsaDecrypt", "maxResponseBytes", "o.query",
            "o.json", "coverHeaders", "hlsManifest", "CENC", "E_CONFIG", "E_RATE_LIMIT",
            "E_CANCELLED", "E_INTERACTION", "purpose: 'play'", "surface: 'home'", "limit: 60",
            "webox.deadOrigins", "8000", "1500", "请求超时",
        )) assertTrue(needle, bundle.source.contains(needle))
    }

    @Test fun loginSettingsFieldsExtracted() {
        val src = sample.replace(
            "settings:{fields:[]}",
            "settings:{fields:[{key:'mobile',label:'手机号',type:'text',default:''},{key:'area',label:'短信区号',type:'text',default:'86'},{key:'password',label:'密码',type:'password',default:''},{key:'code',label:'短信验证码',type:'text',default:''}]}",
        )
        val s = PluginBundle.parse(WeBoxImport.bundle(src)).manifest.settings
        assertEquals(listOf("mobile", "area", "password", "code"), s.map { it.key })
        assertEquals("86", s[1].default)
        assertEquals("secret", s[2].type)
        assertEquals("text", s[0].type)
    }

    @Test fun encryptedContainerRecognized() {
        assertTrue(WeBoxImport.isEncryptedWeBox("WBXJS1.AVHDhMjbTUzWZckT7o3lA"))
        assertTrue(WeBoxImport.isEncryptedWeBox("  WBXJS1.AVHD"))
        assertFalse(WeBoxImport.isEncryptedWeBox(sample))
        assertFalse(WeBoxImport.isWeBox("WBXJS1.AVHDhMjbTUzWZckT7o3lA"))
    }

    // REXENC v2 self-built vector: encrypt the sample source with a known key,
    // wrap it in the container shape, and decrypt back through the public spec.
    private fun rexContainer(plain: String, key: ByteArray): String {
        val iv = ByteArray(12) { it.toByte() }
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(key, "AES"),
            javax.crypto.spec.GCMParameterSpec(128, iv),
        )
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val b64 = java.util.Base64.getEncoder()
        val header = JSONObject()
            .put("v", 2).put("mkv", "rex-1").put("alg", "A256GCM")
            .put("iv", b64.encodeToString(iv))
            .put("kb", b64.encodeToString(ByteArray(60) { 7 }))
        return "REXENC\n$header\n${b64.encodeToString(ct)}"
    }

    @Test fun rexEncRoundTrip() {
        val key = ByteArray(32) { (it * 3 + 1).toByte() }
        val text = rexContainer(sample, key)
        assertTrue(WeBoxImport.isRexEnc(text))
        assertFalse(WeBoxImport.isRexEnc(sample))
        val decoded = WeBoxImport.decodeRexEnc(text) { kb ->
            assertEquals(60, java.util.Base64.getDecoder().decode(kb).size)
            key
        }
        assertEquals(sample, decoded)
        assertTrue(WeBoxImport.isWeBox(decoded))
        // Wrong key → authentication failure with a specific message.
        val wrong = runCatching {
            WeBoxImport.decodeRexEnc(text) { ByteArray(32) }
        }.exceptionOrNull()
        assertTrue(wrong is WeBoxImport.Rejected)
        assertTrue(wrong!!.message!!.contains("认证解密失败"))
        // Bad header version → unsupported message.
        val bad = runCatching {
            WeBoxImport.parseRexEnc(text.replace("\"v\":2", "\"v\":3"))
        }.exceptionOrNull()
        assertTrue(bad!!.message!!.contains("不支持此 REXENC"))
    }

    @Test fun rexKeyFetchAndAuthorizationRefusal() {
        val key = ByteArray(32) { 9 }
        val server = okhttp3.mockwebserver.MockWebServer()
        try {
            server.enqueue(
                okhttp3.mockwebserver.MockResponse().setResponseCode(200)
                    .setBody(JSONObject().put("key", java.util.Base64.getEncoder().encodeToString(key)).toString()),
            )
            server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(403).setBody("{}"))
            server.start()
            val endpoint = server.url("/api/widgets/key-session").toString()
            val kb = java.util.Base64.getEncoder().encodeToString(ByteArray(60) { 7 })
            assertTrue(key.contentEquals(WeBoxImport.fetchRexKey(kb, endpoint)))
            val sent = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals(kb, sent.getString("kb"))
            assertEquals("rex-1", sent.getString("mkv"))
            val refused = runCatching { WeBoxImport.fetchRexKey(kb, endpoint) }.exceptionOrNull()
            assertTrue(refused is WeBoxImport.Rejected)
            assertTrue(refused!!.message!!.contains("需要原服务认可的授权"))
        } finally {
            server.shutdown()
        }
    }

    @Test fun manifestJsonIsValidBundle() {
        val o = JSONObject(WeBoxImport.bundle(sample))
        assertTrue(o.has("manifest") && o.has("files"))
    }
}
