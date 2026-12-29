package tech.semanty.phonebridge

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Base64

class PhoneMcpServer(private val context: Context, port: Int = 8765) : NanoHTTPD(port) {
    private val prefs = context.getSharedPreferences("bridge", Context.MODE_PRIVATE)
    private val token get() = prefs.getString("token", "") ?: ""

    override fun serve(session: IHTTPSession): Response {
        if (session.uri != "/mcp") return response(Response.Status.NOT_FOUND, "Not found")
        if (token.length < 24 || session.headers["authorization"]?.lowercase() != "bearer ${token.lowercase()}") return response(Response.Status.UNAUTHORIZED, "Unauthorized")
        if (session.method != Method.POST) return response(Response.Status.METHOD_NOT_ALLOWED, "Use POST")
        return try {
            val body = HashMap<String, String>(); session.parseBody(body)
            val req = JSONObject(body["postData"] ?: "{}")
            val id = req.opt("id"); val method = req.optString("method")
            val p = req.optJSONObject("params") ?: JSONObject()
            val result = when (method) {
                "initialize" -> JSONObject().put("protocolVersion", "2025-03-26").put("capabilities", JSONObject().put("tools", JSONObject()))
                    .put("serverInfo", JSONObject().put("name", "samsung-phone-bridge").put("version", "1.1.0"))
                "notifications/initialized" -> return newFixedLengthResponse(Response.Status.ACCEPTED, "application/json", "")
                "ping" -> JSONObject()
                "tools/list" -> toolsList()
                "tools/call" -> callTool(p.optString("name"), p.optJSONObject("arguments") ?: JSONObject())
                else -> return rpcError(id, -32601, "Method not found: $method")
            }
            newFixedLengthResponse(Response.Status.OK, "application/json", JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result).toString())
                .apply { addHeader("MCP-Protocol-Version", "2025-03-26") }
        } catch (e: Exception) { response(Response.Status.BAD_REQUEST, e.message ?: "Bad request") }
    }
    private fun response(status: Response.Status, message: String) =
        newFixedLengthResponse(status, "application/json", JSONObject().put("error", message).toString())
    private fun rpcError(id: Any?, code: Int, message: String) =
        newFixedLengthResponse(Response.Status.OK, "application/json", JSONObject().put("jsonrpc", "2.0").put("id", id).put("error", JSONObject().put("code", code).put("message", message)).toString())
    private fun schema(description: String) = JSONObject().put("type", "string").put("description", description)
    private fun tool(name: String, description: String, props: JSONObject) = JSONObject().put("name", name).put("description", description)
        .put("inputSchema", JSONObject().put("type", "object").put("properties", props).put("required", JSONArray()))
    private fun toolsList() = JSONObject().put("tools", JSONArray()
        .put(tool("phone_status", "Get phone model and Android version", JSONObject()))
        .put(tool("phone_list_files", "List files in the selected shared folder", JSONObject().put("path", schema("Relative folder path; empty for root"))))
        .put(tool("phone_read_text_file", "Read a UTF-8 text file (up to 200 KB)", JSONObject().put("path", schema("Relative file path"))))
        .put(tool("phone_read_file_base64", "Read a file as base64 (up to 5 MB)", JSONObject().put("path", schema("Relative file path")))))
    private fun callTool(name: String, args: JSONObject): JSONObject {
        val data = when (name) {
            "phone_status" -> JSONObject().put("model", Build.MODEL).put("manufacturer", Build.MANUFACTURER).put("android", Build.VERSION.RELEASE).put("server", "running")
            "phone_list_files" -> listFiles(args.optString("path", ""))
            "phone_read_text_file" -> JSONObject().put("text", readBytes(args.getString("path"), 200_000).toString(Charsets.UTF_8).take(20_000))
            "phone_read_file_base64" -> JSONObject().put("base64", Base64.getEncoder().encodeToString(readBytes(args.getString("path"), 5_000_000)))
            else -> throw IllegalArgumentException("Unknown tool: $name")
        }
        return JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", data.toString())))
    }
    private fun root() = Uri.parse(prefs.getString("folder_uri", null) ?: error("Select a shared folder in the app."))
    private fun resolve(path: String): Uri {
        require(!path.startsWith("/") && !path.split("/").contains("..")) { "Invalid relative path" }
        val tree = root(); var current = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        for (part in path.split("/").filter { it.isNotBlank() }) {
            val childUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(current)); var found: String? = null
            context.contentResolver.query(childUri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
                while (it.moveToNext()) if (it.getString(1) == part) found = it.getString(0)
            }
            current = found?.let { DocumentsContract.buildDocumentUriUsingTree(tree, it) } ?: error("Not found: $part")
        }
        return current
    }
    private fun listFiles(path: String): JSONObject {
        val tree = root(); val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(resolve(path))); val items = JSONArray()
        context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE), null, null, null)?.use {
            while (it.moveToNext()) items.put(JSONObject().put("name", it.getString(0)).put("mime_type", it.getString(1)).put("size", if (it.isNull(2)) JSONObject.NULL else it.getLong(2)))
        }
        return JSONObject().put("path", path).put("items", items)
    }
    private fun readBytes(path: String, limit: Long): ByteArray {
        val out = ByteArrayOutputStream()
        context.contentResolver.openInputStream(resolve(path)).use { input ->
            requireNotNull(input) { "Cannot open file" }; val b = ByteArray(8192); var total = 0L
            while (true) { val n = input.read(b); if (n < 0) break; total += n; require(total <= limit) { "File exceeds limit" }; out.write(b, 0, n) }
        }
        return out.toByteArray()
    }
}