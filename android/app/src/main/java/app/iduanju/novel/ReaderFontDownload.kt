package app.iduanju.novel

import android.content.Context
import android.graphics.Typeface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/** Same optional SIL-OFL fonts/versions as iOS NovelFonts. Apple's proprietary fonts are never copied.
 * Mirrors are tried in the same order as iOS NovelFonts.Entry.mirrors: jsDelivr (fastly) first,
 * jsDelivr (cdn) second, GitHub raw last; a mirror that sends nothing for 20 s is abandoned. */
internal object ReaderFontDownload {
    private data class Font(val root:String,val path:String,val license:String)
    private val fonts=mapOf(
        "wenkai" to Font("lxgw/LxgwWenKai-Lite/v1.530","fonts/TTF/LXGWWenKaiLite-Regular.ttf","OFL.txt"),
        "sourceserif" to Font("adobe-fonts/source-han-serif/2.003R","SubsetOTF/CN/SourceHanSerifCN-Regular.otf","LICENSE.txt"),
        "sourcesans" to Font("adobe-fonts/source-han-sans/2.005R","SubsetOTF/CN/SourceHanSansCN-Regular.otf","LICENSE.txt")
    )

    internal data class DownloadedFont(val license:String,val bytes:ByteArray)

    /** Mirror bases in try order for a font root ("owner/repo/tag"). */
    internal fun mirrorBases(root:String):List<String>{
        val spec=root.substringBeforeLast('/')+"@"+root.substringAfterLast('/')
        return listOf(
            "https://fastly.jsdelivr.net/gh/$spec/",
            "https://cdn.jsdelivr.net/gh/$spec/",
            "https://raw.githubusercontent.com/$root/"
        )
    }

    /** Per-mirror timeouts: 20 s with no data abandons the mirror (iOS timeoutIntervalForRequest),
     * 120 s caps one mirror's whole download. */
    private fun mirrorClient()=OkHttpClient.Builder()
        .connectTimeout(20,TimeUnit.SECONDS)
        .readTimeout(20,TimeUnit.SECONDS)
        .writeTimeout(20,TimeUnit.SECONDS)
        .callTimeout(120,TimeUnit.SECONDS)
        .build()

    private fun bytes(client:OkHttpClient,url:String,max:Int):ByteArray=
        client.newCall(Request.Builder().url(url).build()).execute().use{r->
            check(r.isSuccessful){"字体下载失败：HTTP ${r.code}"};val out=java.io.ByteArrayOutputStream()
            r.body!!.byteStream().use{input->val buffer=ByteArray(16384);while(true){val n=input.read(buffer);if(n<0)break;check(out.size()+n<=max){"字体文件过大"};out.write(buffer,0,n)}};out.toByteArray()
        }

    /** Tries each mirror base in turn; license + font must both come from the same mirror.
     * Any failure on a mirror (HTTP error, timeout, bad license) moves on to the next one;
     * when every mirror fails the last mirror's error is thrown (same as iOS NovelFonts.download).
     * Cancellation is never swallowed as a mirror failure. */
    internal suspend fun downloadFromMirrors(
        bases:List<String>,licensePath:String,fontPath:String,
        clientFactory:()->OkHttpClient=::mirrorClient
    ):DownloadedFont{
        var last:Exception?=null
        for(base in bases){
            try{
                val client=clientFactory()
                val license=bytes(client,base+licensePath,200000).toString(Charsets.UTF_8)
                check(license.contains("SIL OPEN FONT LICENSE",ignoreCase=true)){"字体授权信息不完整，未安装"}
                return DownloadedFont(license,bytes(client,base+fontPath,24*1024*1024))
            }catch(e:CancellationException){throw e}
            catch(e:Exception){last=e}
        }
        throw last?:error("字体下载失败")
    }

    suspend fun fetch(context:Context,id:String)=withContext(Dispatchers.IO){
        val font=fonts[id]?:error("未知字体");val dir=File(context.filesDir,"novel-fonts").apply{mkdirs()}
        val downloaded=downloadFromMirrors(mirrorBases(font.root),font.license,font.path)
        currentCoroutineContext().ensureActive()
        val tmp=File(dir,"$id.part")
        try{tmp.writeBytes(downloaded.bytes);currentCoroutineContext().ensureActive();Typeface.createFromFile(tmp)
            java.nio.file.Files.move(tmp.toPath(),File(dir,"$id.font").toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }finally{tmp.delete()}
        File(dir,"$id-LICENSE.txt").writeText(downloaded.license)
    }
}
