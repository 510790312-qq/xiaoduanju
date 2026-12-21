package app.iduanju.core.tool

data class ToolRequest(
    val method: String = "GET",
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null,
    val contentType: String? = null,
    val responseType: String = "text",
    val timeoutMs: Long = 30_000L,
    val retries: Int = 0,
    val followRedirects: Boolean = true,
)

data class ToolResponse(
    val status: Int,
    val url: String,
    val headers: Map<String, String>,
    val body: String,
)

fun interface ToolRequestExecutor {
    fun execute(request: ToolRequest): ToolResponse
}
