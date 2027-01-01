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

    @Test fun manifestJsonIsValidBundle() {
        val o = JSONObject(WeBoxImport.bundle(sample))
        assertTrue(o.has("manifest") && o.has("files"))
    }
}
