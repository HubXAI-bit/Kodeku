package com.kodeku.editor

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.Editable
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import java.io.File

private val FG = Color.parseColor("#D4D4D4")
private val C_KEY = Color.parseColor("#569CD6")
private val C_STR = Color.parseColor("#CE9178")
private val C_COM = Color.parseColor("#6A9955")
private val C_NUM = Color.parseColor("#B5CEA8")
private val TAB_ACTIVE = Color.parseColor("#1E1E1E")
private val TAB_IDLE = Color.parseColor("#2D2D2D")

private val KEYWORDS = Regex(
    "\\b(abstract|as|async|await|break|case|catch|class|const|continue|def|default|do|else|enum|export|" +
        "extends|false|final|finally|for|fun|function|if|implements|import|in|interface|is|lambda|let|new|null|" +
        "object|override|package|private|protected|public|return|self|static|struct|super|switch|this|throw|" +
        "true|try|typeof|val|var|void|when|while|with|yield|None|True|False|from|elif|then|fi)\\b"
)
private val NUMBER = Regex("\\b\\d+(\\.\\d+)?\\b")
private val STRING = Regex("\"(\\\\.|[^\"\\\\\\n])*\"|'(\\\\.|[^'\\\\\\n])*'")
private val SLASH_COMMENT = Regex("//[^\\n]*|/\\*[\\s\\S]*?\\*/")
private val HASH_COMMENT = Regex("#[^\\n]*")
private val XML_COMMENT = Regex("<!--[\\s\\S]*?-->")
private val HASH_EXT = setOf("py", "sh", "rb", "yml", "yaml", "toml", "properties", "conf", "gitignore")

class Doc(var name: String, var file: File?, val uri: Uri?, var text: String) {
    var modified = false
    var cursor = 0
}

class MainActivity : AppCompatActivity() {

    private lateinit var drawer: DrawerLayout
    private lateinit var editor: CodeEditText
    private lateinit var lineNumbers: TextView
    private lateinit var tabsBar: LinearLayout
    private lateinit var status: TextView
    private lateinit var explorer: ListView
    private lateinit var root: File

    private val docs = mutableListOf<Doc>()
    private var current: Doc? = null
    private var loading = false
    private var lastLines = -1
    private var lastQuery = ""
    private var selectedDir: File? = null
    private val expanded = mutableSetOf<String>()
    private val entries = mutableListOf<File>()
    private val handler = Handler(Looper.getMainLooper())
    private val highlightTask = Runnable { highlight() }

    private val openLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            r.data?.data?.let { openUri(it) }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        drawer = findViewById(R.id.drawer)
        editor = findViewById(R.id.editor)
        lineNumbers = findViewById(R.id.lineNumbers)
        tabsBar = findViewById(R.id.tabsBar)
        status = findViewById(R.id.status)
        explorer = findViewById(R.id.explorer)

        root = File(getExternalFilesDir(null) ?: filesDir, "workspace").also { it.mkdirs() }
        if (root.list().isNullOrEmpty()) seedWorkspace()

        editor.setHorizontallyScrolling(true)
        editor.onCursor = { updateStatus() }
        editor.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (loading) return
                current?.let { if (!it.modified) { it.modified = true; renderTabs() } }
                updateLineNumbers()
                updateStatus()
                handler.removeCallbacks(highlightTask)
                handler.postDelayed(highlightTask, 200)
            }
        })

        findViewById<View>(R.id.btnMenu).setOnClickListener { toggleDrawer() }
        findViewById<View>(R.id.btnSave).setOnClickListener { save() }
        findViewById<View>(R.id.btnFind).setOnClickListener { findDialog() }
        findViewById<View>(R.id.btnOpen).setOnClickListener {
            openLauncher.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                )
            })
        }
        findViewById<View>(R.id.btnNewFile).setOnClickListener { newEntry(false) }
        findViewById<View>(R.id.btnNewFolder).setOnClickListener { newEntry(true) }

        explorer.setOnItemClickListener { _, _, pos, _ ->
            val f = entries[pos]
            if (f.isDirectory) {
                selectedDir = f
                if (!expanded.add(f.absolutePath)) expanded.remove(f.absolutePath)
                refreshTree()
            } else {
                selectedDir = f.parentFile
                openFile(f)
                drawer.closeDrawers()
            }
        }
        explorer.setOnItemLongClickListener { _, _, pos, _ -> itemMenu(entries[pos]); true }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (drawer.isDrawerOpen(GravityCompat.START)) {
                    drawer.closeDrawers()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        buildExtraKeys()
        refreshTree()
        val readme = File(root, "README.md")
        if (readme.exists()) openFile(readme) else show(null)
    }

    override fun onPause() {
        super.onPause()
        docs.filter { it.modified }.forEach { save(it, false) }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_S) {
            save()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---------- Dokumen & tab ----------

    private fun show(doc: Doc?) {
        current?.let {
            it.text = editor.text.toString()
            it.cursor = editor.selectionStart.coerceAtLeast(0)
        }
        current = doc
        loading = true
        editor.setText(doc?.text ?: "")
        editor.isEnabled = doc != null
        loading = false
        lastLines = -1
        updateLineNumbers()
        highlight()
        if (doc != null) editor.setSelection(doc.cursor.coerceIn(0, editor.text.length))
        renderTabs()
        updateStatus()
    }

    private fun openFile(f: File) {
        docs.firstOrNull { it.file?.absolutePath == f.absolutePath }?.let { show(it); return }
        if (f.length() > 2_000_000) { toast("File terlalu besar (>2 MB)"); return }
        val text = try { f.readText() } catch (e: Exception) { toast("Gagal membuka: ${e.message}"); return }
        val d = Doc(f.name, f, null, text)
        docs.add(d)
        show(d)
    }

    private fun openUri(u: Uri) {
        docs.firstOrNull { it.uri == u }?.let { show(it); return }
        val text = try {
            contentResolver.openInputStream(u)?.bufferedReader()?.use { it.readText() } ?: ""
        } catch (e: Exception) { toast("Gagal membuka: ${e.message}"); return }
        var name = "file"
        try {
            contentResolver.query(u, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (i >= 0) name = c.getString(i)
                }
            }
            contentResolver.takePersistableUriPermission(
                u, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: Exception) {}
        val d = Doc(name, null, u, text)
        docs.add(d)
        show(d)
    }

    private fun save(d: Doc? = current, announce: Boolean = true): Boolean {
        if (d == null) return false
        if (d === current) d.text = editor.text.toString()
        val f = d.file
        try {
            if (f != null) {
                f.writeText(d.text)
            } else if (d.uri != null) {
                contentResolver.openOutputStream(d.uri, "wt")?.bufferedWriter()?.use { it.write(d.text) }
            }
            d.modified = false
        } catch (e: Exception) {
            toast("Gagal menyimpan: ${e.message}")
            return false
        }
        renderTabs()
        updateStatus()
        if (announce) toast("Tersimpan: ${d.name}")
        return true
    }

    private fun closeDoc(d: Doc) {
        if (d === current) d.text = editor.text.toString()
        val doClose: () -> Unit = {
            val i = docs.indexOf(d)
            docs.remove(d)
            if (d === current) {
                current = null
                show(docs.getOrNull(minOf(i, docs.size - 1)))
            } else renderTabs()
        }
        if (d.modified) {
            AlertDialog.Builder(this)
                .setMessage("Simpan perubahan ke ${d.name}?")
                .setPositiveButton("Simpan") { _, _ -> if (save(d)) doClose() }
                .setNegativeButton("Buang") { _, _ -> doClose() }
                .setNeutralButton("Batal", null)
                .show()
        } else doClose()
    }

    private fun closeUnder(f: File) {
        val p = f.absolutePath
        val gone = docs.filter { d ->
            d.file?.absolutePath?.let { it == p || it.startsWith(p + File.separator) } == true
        }
        if (gone.isEmpty()) return
        val wasCurrent = gone.any { it === current }
        if (wasCurrent) current = null
        docs.removeAll(gone)
        if (wasCurrent) show(docs.lastOrNull()) else renderTabs()
    }

    private fun renderTabs() {
        tabsBar.removeAllViews()
        for (d in docs) {
            val active = d === current
            val tab = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(if (active) TAB_ACTIVE else TAB_IDLE)
                setPadding(dp(12), 0, dp(2), 0)
            }
            val title = TextView(this).apply {
                text = d.name + if (d.modified) " ●" else ""
                setTextColor(if (active) Color.WHITE else Color.parseColor("#969696"))
                textSize = 13f
                setOnClickListener { show(d) }
            }
            val close = TextView(this).apply {
                text = "✕"
                setTextColor(Color.parseColor("#969696"))
                textSize = 12f
                setPadding(dp(10), dp(10), dp(10), dp(10))
                setOnClickListener { closeDoc(d) }
            }
            tab.addView(title)
            tab.addView(close)
            tabsBar.addView(
                tab,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
        }
    }

    // ---------- Editor ----------

    private fun updateLineNumbers() {
        val t = editor.text
        var n = 1
        for (i in 0 until t.length) if (t[i] == '\n') n++
        if (n != lastLines) {
            lastLines = n
            lineNumbers.text = (1..n).joinToString("\n")
        }
    }

    private fun updateStatus() {
        val d = current
        if (d == null) { status.text = "KodeKu — siap"; return }
        val t = editor.text
        val pos = editor.selectionStart.coerceIn(0, t.length)
        var line = 1
        var col = 1
        for (i in 0 until pos) { if (t[i] == '\n') { line++; col = 1 } else col++ }
        status.text = "Ln $line, Col $col    ${langOf(d.name)}    UTF-8" + if (d.modified) "    ●" else ""
    }

    private fun langOf(n: String) = when (n.substringAfterLast('.', "").lowercase()) {
        "kt", "kts" -> "Kotlin"
        "java" -> "Java"
        "py" -> "Python"
        "js" -> "JavaScript"
        "ts" -> "TypeScript"
        "json" -> "JSON"
        "xml" -> "XML"
        "html" -> "HTML"
        "css" -> "CSS"
        "md" -> "Markdown"
        "sh" -> "Shell"
        "c", "h" -> "C"
        "cpp" -> "C++"
        "yml", "yaml" -> "YAML"
        else -> "Teks"
    }

    private fun highlight() {
        val d = current ?: return
        val t = editor.text
        for (s in t.getSpans(0, t.length, ForegroundColorSpan::class.java)) t.removeSpan(s)
        val ext = d.name.substringAfterLast('.', "").lowercase()
        if (t.length > 150_000 || ext == "txt") return
        val src = t.toString()
        fun paint(re: Regex, color: Int) {
            for (m in re.findAll(src)) {
                t.setSpan(ForegroundColorSpan(color), m.range.first, m.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        if (ext != "md" && ext != "json") paint(KEYWORDS, C_KEY)
        paint(NUMBER, C_NUM)
        paint(STRING, C_STR)
        when {
            ext in HASH_EXT -> paint(HASH_COMMENT, C_COM)
            ext == "html" || ext == "xml" || ext == "svg" -> paint(XML_COMMENT, C_COM)
            ext == "md" || ext == "json" -> {}
            else -> paint(SLASH_COMMENT, C_COM)
        }
    }

    private fun insert(s: String) {
        if (current == null) return
        val a = editor.selectionStart.coerceAtLeast(0)
        val b = editor.selectionEnd.coerceAtLeast(0)
        editor.text.replace(minOf(a, b), maxOf(a, b), s)
    }

    private fun buildExtraKeys() {
        val bar = findViewById<LinearLayout>(R.id.extraKeys)
        val keys = listOf(
            "TAB" to "    ", "{" to "{", "}" to "}", "(" to "(", ")" to ")", "[" to "[", "]" to "]",
            ";" to ";", "\"" to "\"", "'" to "'", "=" to "=", "<" to "<", ">" to ">", "/" to "/",
            "!" to "!", "&" to "&", "|" to "|", "_" to "_", ":" to ":", "#" to "#"
        )
        for ((label, ins) in keys) {
            val v = TextView(this).apply {
                text = label
                setTextColor(FG)
                textSize = 15f
                gravity = Gravity.CENTER
                minWidth = dp(44)
                setPadding(dp(10), 0, dp(10), 0)
                setOnClickListener { insert(ins) }
            }
            bar.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }

    // ---------- Cari & ganti ----------

    private fun findDialog() {
        if (current == null) return
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val find = EditText(this).apply { hint = "Cari"; setSingleLine(); setText(lastQuery) }
        val repl = EditText(this).apply { hint = "Ganti dengan"; setSingleLine() }
        box.addView(find)
        box.addView(repl)
        AlertDialog.Builder(this)
            .setTitle("Cari & Ganti")
            .setView(box)
            .setPositiveButton("Berikutnya") { _, _ -> lastQuery = find.text.toString(); findNext() }
            .setNeutralButton("Ganti semua") { _, _ -> replaceAll(find.text.toString(), repl.text.toString()) }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun findNext() {
        if (lastQuery.isEmpty()) return
        val t = editor.text.toString()
        var i = t.indexOf(lastQuery, editor.selectionEnd.coerceAtLeast(0), ignoreCase = true)
        if (i < 0) i = t.indexOf(lastQuery, 0, ignoreCase = true)
        if (i < 0) { toast("Tidak ditemukan"); return }
        editor.requestFocus()
        editor.setSelection(i, i + lastQuery.length)
    }

    private fun replaceAll(q: String, r: String) {
        if (q.isEmpty() || current == null) return
        val t = editor.text.toString()
        val n = Regex(Regex.escape(q), RegexOption.IGNORE_CASE).findAll(t).count()
        editor.setText(t.replace(q, r, ignoreCase = true))
        toast("$n diganti")
    }

    // ---------- Explorer ----------

    private fun seedWorkspace() {
        File(root, "README.md").writeText(
            "# Selamat datang di KodeKu\n\n" +
                "Editor kode ringan untuk Android, terinspirasi VS Code.\n\n" +
                "- Buka Explorer dengan tombol ☰\n" +
                "- Tahan file/folder untuk ganti nama atau hapus\n" +
                "- Tombol Buka: edit file dari penyimpanan HP\n" +
                "- Tombol Cari: cari dan ganti teks\n" +
                "- Ctrl+S menyimpan (keyboard fisik)\n"
        )
        File(root, "contoh").mkdirs()
        File(root, "contoh/hello.kt").writeText(
            "// Contoh Kotlin\nfun main() {\n    val nama = \"KodeKu\"\n    println(\"Halo, \$nama!\")\n}\n"
        )
    }

    private fun refreshTree() {
        entries.clear()
        fun walk(dir: File) {
            val kids = dir.listFiles()
                ?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })) ?: return
            for (k in kids) {
                entries.add(k)
                if (k.isDirectory && k.absolutePath in expanded) walk(k)
            }
        }
        walk(root)
        explorer.adapter = object : ArrayAdapter<File>(this, 0, entries) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val f = getItem(position)!!
                val tv = (convertView as? TextView) ?: TextView(context).apply {
                    textSize = 14f
                    setTextColor(FG)
                }
                val depth = f.relativeTo(root).path.count { it == File.separatorChar }
                tv.setPadding(dp(10 + depth * 14), dp(9), dp(8), dp(9))
                val icon = if (f.isDirectory) (if (f.absolutePath in expanded) "▾ " else "▸ ") else "    "
                tv.text = icon + f.name
                return tv
            }
        }
    }

    private fun newEntry(folder: Boolean) {
        prompt(if (folder) "Nama folder" else "Nama file") { n ->
            if (n.isBlank() || n.contains("..")) { toast("Nama tidak valid"); return@prompt }
            val base = selectedDir?.takeIf { it.exists() } ?: root
            val t = File(base, n)
            if (t.exists()) { toast("Sudah ada"); return@prompt }
            try {
                if (folder) t.mkdirs() else { t.parentFile?.mkdirs(); t.createNewFile() }
            } catch (e: Exception) { toast("Gagal: ${e.message}"); return@prompt }
            expanded.add(base.absolutePath)
            refreshTree()
            if (!folder) { openFile(t); drawer.closeDrawers() }
        }
    }

    private fun itemMenu(f: File) {
        AlertDialog.Builder(this).setTitle(f.name)
            .setItems(arrayOf("Ganti nama", "Hapus")) { _, which ->
                if (which == 0) {
                    prompt("Nama baru", f.name) { n ->
                        val t = File(f.parentFile, n)
                        if (n.isBlank() || n.contains('/') || t.exists()) {
                            toast("Nama tidak valid / sudah ada")
                        } else if (f.isDirectory) {
                            closeUnder(f); f.renameTo(t); refreshTree()
                        } else if (f.renameTo(t)) {
                            docs.firstOrNull { it.file?.absolutePath == f.absolutePath }
                                ?.let { it.file = t; it.name = n }
                            refreshTree(); renderTabs(); updateStatus()
                        }
                    }
                } else {
                    AlertDialog.Builder(this).setMessage("Hapus ${f.name}?")
                        .setPositiveButton("Hapus") { _, _ ->
                            closeUnder(f); f.deleteRecursively(); refreshTree()
                        }
                        .setNegativeButton("Batal", null).show()
                }
            }.show()
    }

    // ---------- Util ----------

    private fun prompt(title: String, initial: String = "", onOk: (String) -> Unit) {
        val input = EditText(this).apply { setText(initial); setSingleLine() }
        AlertDialog.Builder(this).setTitle(title).setView(input)
            .setPositiveButton("OK") { _, _ -> onOk(input.text.toString().trim()) }
            .setNegativeButton("Batal", null).show()
    }

    private fun toggleDrawer() {
        if (drawer.isDrawerOpen(GravityCompat.START)) drawer.closeDrawers()
        else drawer.openDrawer(GravityCompat.START)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}
