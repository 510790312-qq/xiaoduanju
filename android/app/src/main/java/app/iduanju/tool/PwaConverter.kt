package app.iduanju.tool

import app.iduanju.core.tool.ToolCatalog
import app.iduanju.core.tool.ToolDescriptor
import app.iduanju.core.tool.ToolMode
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI

object PwaConverter {
    fun convert(manifest: JSONObject, sourceUrl: String): ToolCatalog {
        val start = manifest.optString("start_url").ifBlank { manifest.optString("startUrl") }.ifBlank { sourceUrl }
        val homepage = URI(sourceUrl).resolve(start).toString()
        val name = manifest.optString("short_name").ifBlank { manifest.optString("name") }.ifBlank { URI(homepage).host ?: "网页工具" }
        val icons = manifest.optJSONArray("icons")
        val icon = icons?.optJSONObject(0)?.optString("src")?.let { URI(homepage).resolve(it).toString() }.orEmpty()
        return ToolCatalog(listOf(ToolDescriptor(
            id = "web-app", name = name.take(200), description = manifest.optString("description"),
            mode = ToolMode.WEB, homepage = homepage, icon = icon,
        )))
    }

    fun fromHtml(html: String, sourceUrl: String): ToolCatalog {
        val document = Jsoup.parse(html, sourceUrl)
        val title = document.selectFirst("meta[property=og:title]")?.attr("content")
            ?: document.title().ifBlank { URI(sourceUrl).host ?: "网页工具" }
        return convert(JSONObject().put("name", title).put("description", document.selectFirst("meta[name=description]")?.attr("content").orEmpty()), sourceUrl)
    }
}
