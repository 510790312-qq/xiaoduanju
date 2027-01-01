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
        )) assertTrue(needle, bundle.source.contains(needle))
    }

    @Test fun encryptedContainerRecognized() {
        assertTrue(WeBoxImport.isEncryptedWeBox("WBXJS1.AVHDhMjbTUzWZckT7o3lA"))
        assertTrue(WeBoxImport.isEncryptedWeBox("  WBXJS1.AVHD"))
        assertFalse(WeBoxImport.isEncryptedWeBox(sample))
        assertFalse(WeBoxImport.isWeBox("WBXJS1.AVHDhMjbTUzWZckT7o3lA"))
    }

    @Test fun manifestJsonIsValidBundle() {
        val o = JSONObject(WeBoxImport.bundle(sample))
        assertTrue(o.has("manifest") && o.has("files"))
    }
}
