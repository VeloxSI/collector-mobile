package com.example.csicollector

import android.app.Dialog
import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.IOException
import java.io.BufferedOutputStream
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownServiceException
import java.util.Locale
import java.util.concurrent.Executors

/** Idle-only file browser. Owns its lease and worker, separate from UDP clock and camera work. */
internal class SdCardScreen(
    private val context: Context,
    endpoint: () -> SdEndpoint?,
    private val availability: () -> String?,
    private val requestSave: (String, String, (Uri?) -> Unit) -> Unit,
    private val onBusyChanged: (Boolean) -> Unit,
    private val onReturnToCollection: () -> Unit
) {
    private val style = NativeUi(context)
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "sd-card-files") }
    private val client = SdCardClient(endpoint)
    private var opened = false
    private var destroyed = false
    private var closing = false
    private var working = false
    private var epoch = 0
    private var invalidating = false
    private var blocked: String? = null
    private var failed = false
    private var compact = false
    private var folder = "/"
    private var nextOffset: Int? = null
    private val entries = ArrayList<SdEntry>()
    private var dialog: Dialog? = null
    var awaitingDestination = false
        private set
    val busy: Boolean get() = working || awaitingDestination || closing || invalidating

    val view = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(style.dp(4), style.dp(4), style.dp(4), 0)
    }
    private val heading = style.text(24f, bold = true).apply { text = "SD card" }
    private val description = style.text(13f, muted = true).apply {
        text = "Manage recordings while collection is stopped."
        setPadding(0, style.dp(3), 0, style.dp(10))
    }
    private val path = style.text(14f, bold = true).apply {
        typeface = Typeface.MONOSPACE
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.MIDDLE
        setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
        background = style.rounded(radius = 12, stroke = true)
        text = "/"
        contentDescription = "Current folder: SD card root"
    }
    private val toolbar = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private val up = style.button("Up").apply { setOnClickListener { navigate(SdPaths.parent(folder)) } }
    private val create = style.button("New folder").apply { setOnClickListener { editName(null) } }
    private val more = style.button("More").apply { setOnClickListener { showCardMenu(this) } }
    private val message = style.text(13f, muted = true).apply {
        setPadding(style.dp(4), style.dp(8), style.dp(4), style.dp(8))
        text = "Opening SD card…"
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        maxLines = 4
        ellipsize = TextUtils.TruncateAt.END
    }
    private val empty = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(style.dp(24), style.dp(16), style.dp(24), style.dp(16))
    }
    private val emptyTitle = style.text(18f, bold = true).apply { gravity = Gravity.CENTER }
    private val emptyScroll = ScrollView(context).apply { isFillViewport = true; addView(empty) }
    private val emptyBody = style.text(14f, muted = true).apply {
        gravity = Gravity.CENTER
        setPadding(0, style.dp(8), 0, style.dp(16))
    }
    private val retry = style.button("Refresh", primary = true).apply {
        setOnClickListener { if (!client.hasLease) acquire() else load(false) }
    }
    private val back = style.button("Back to collection").apply { setOnClickListener { onReturnToCollection() } }
    private val adapter = EntryAdapter()
    private val list = ListView(context).apply {
        divider = null
        dividerHeight = style.dp(4)
        clipToPadding = false
        setPadding(0, 0, 0, style.dp(8))
        adapter = this@SdCardScreen.adapter
        setOnItemClickListener { _, _, position, _ ->
            if (allowed()) entries.getOrNull(position)?.let { entry ->
                if (entry.directory) navigate(entry.path) else showEntryMenu(entry, getChildAt(position - firstVisiblePosition) ?: this)
            }
        }
    }
    private val pages = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val count = style.text(12f, muted = true)
    private val loadMore = style.button("Load more").apply { setOnClickListener { load(true) } }
    private val transfer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
        background = style.rounded(radius = 12, stroke = true)
        visibility = View.GONE
    }
    private val transferText = style.text(13f).apply { maxLines = 3; typeface = Typeface.MONOSPACE }
    private val cancel = style.button("Cancel download").apply {
        setOnClickListener {
            client.cancel()
            text = "Cancelling…"
            isEnabled = false
        }
    }
    private val renew = object : Runnable {
        override fun run() {
            if (!opened || destroyed) return
            if (!working && !closing && !invalidating && client.hasLease && blocked == null) {
                val id = epoch
                worker.execute {
                    try { client.beginOperation(); client.renew() }
                    catch (error: Exception) { handler.post { if (valid(id)) invalidate(errorText(error)) } }
                }
            }
            handler.postDelayed(this, 20_000L)
        }
    }

    init {
        view.addView(heading)
        view.addView(description)
        view.addView(path)
        toolbar.addView(up, LinearLayout.LayoutParams(0, -2, 0.7f).apply { rightMargin = style.dp(6) })
        toolbar.addView(create, LinearLayout.LayoutParams(0, -2, 1.4f).apply { rightMargin = style.dp(6) })
        toolbar.addView(more, LinearLayout.LayoutParams(0, -2, 0.8f))
        view.addView(toolbar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
        view.addView(message)
        empty.addView(emptyTitle)
        empty.addView(emptyBody)
        empty.addView(retry)
        empty.addView(back)
        val content = android.widget.FrameLayout(context)
        content.addView(list, android.widget.FrameLayout.LayoutParams(-1, -1))
        content.addView(emptyScroll, android.widget.FrameLayout.LayoutParams(-1, -1))
        view.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        pages.addView(count, LinearLayout.LayoutParams(0, -2, 1f))
        pages.addView(loadMore)
        view.addView(pages)
        transfer.addView(transferText)
        transfer.addView(cancel)
        view.addView(transfer, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(4) })
        updateLayout()
        render()
    }

    /** Reuses the same list, lease and transfer when the phone rotates. */
    fun updateLayout() {
        compact = context.resources.configuration.screenHeightDp < 440
        heading.visibility = if (compact) View.GONE else View.VISIBLE
        description.visibility = if (compact) View.GONE else View.VISIBLE
        path.maxLines = if (compact) 1 else 2
        path.setPadding(style.dp(12), style.dp(if (compact) 5 else 10), style.dp(12), style.dp(if (compact) 5 else 10))
        message.setPadding(style.dp(4), style.dp(if (compact) 4 else 8), style.dp(4), style.dp(if (compact) 4 else 8))
        message.maxLines = if (compact) 2 else 4
        empty.setPadding(style.dp(16), style.dp(if (compact) 4 else 16), style.dp(16), style.dp(if (compact) 4 else 16))
        emptyBody.maxLines = if (compact) 3 else 6
        transfer.orientation = if (compact) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        transfer.gravity = Gravity.CENTER_VERTICAL
        transferText.maxLines = if (compact) 2 else 3
        transferText.layoutParams = if (compact) LinearLayout.LayoutParams(0, -2, 1f)
            else LinearLayout.LayoutParams(-1, -2)
        cancel.layoutParams = if (compact) LinearLayout.LayoutParams(style.dp(125), -2).apply { leftMargin = style.dp(8) }
            else LinearLayout.LayoutParams(-1, -2)
        render()
    }

    fun open() {
        if (destroyed || closing || opened) return
        opened = true
        epoch++
        blocked = availability()
        handler.removeCallbacks(renew)
        handler.postDelayed(renew, 20_000L)
        if (blocked == null) acquire() else render()
    }

    /** Called by the activity's existing status refresh; it performs no network work by itself. */
    fun refreshAvailability() {
        if (!opened || destroyed || closing) return
        val reason = availability()
        if (reason != null && reason != blocked) invalidate(reason)
        else if (reason == null && blocked != null && !invalidating && !working) {
            blocked = null
            message.text = "Connection restored. Refresh to open the SD card."
            render()
        }
    }

    fun close(onReleased: (Boolean) -> Unit = {}) {
        if (destroyed) { onReleased(false); return }
        if (closing) return
        opened = false
        closing = true
        epoch++
        awaitingDestination = false
        dialog?.dismiss(); dialog = null
        handler.removeCallbacks(renew)
        client.cancel()
        onBusyChanged(true)
        render()
        worker.execute {
            val released = runCatching { client.release() }.isSuccess
            handler.post {
                if (destroyed) return@post
                closing = false
                working = false
                invalidating = false
                entries.clear()
                nextOffset = null
                transfer.visibility = View.GONE
                onBusyChanged(false)
                onReleased(released)
            }
        }
    }

    fun destroy() {
        if (destroyed) return
        opened = false
        destroyed = true
        epoch++
        handler.removeCallbacksAndMessages(null)
        dialog?.dismiss(); dialog = null
        client.cancel()
        worker.execute { runCatching { client.release() } }
        worker.shutdown()
    }

    private fun acquire() {
        if (!guard()) return
        folder = "/"
        entries.clear()
        nextOffset = null
        runOperation("Opening SD card…", { client.acquire(); client.list(folder) }) { page ->
            entries.addAll(page.entries)
            nextOffset = page.nextOffset
            message.text = "Collection is paused while this window is open."
        }
    }

    private fun navigate(newFolder: String) {
        if (!allowed()) return
        folder = newFolder
        entries.clear()
        nextOffset = null
        load(false)
    }

    private fun load(append: Boolean) {
        if (!allowed()) return
        val offset = if (append) nextOffset ?: return else 0
        runOperation("Loading ${if (folder == "/") "SD card" else SdPaths.name(folder)}…", { client.list(folder, offset) }) { page ->
            if (!append) entries.clear()
            entries.addAll(page.entries)
            nextOffset = page.nextOffset
            message.text = "Collection is paused while this window is open."
        }
    }

    private fun <T> runOperation(label: String, action: () -> T, done: (T) -> Unit) {
        if (working || awaitingDestination || closing || destroyed) return
        val id = epoch
        working = true
        failed = false
        onBusyChanged(true)
        message.text = label
        client.beginOperation()
        render()
        worker.execute {
            val result = runCatching(action)
            handler.post {
                if (!valid(id)) return@post
                working = false
                onBusyChanged(false)
                result.onSuccess(done).onFailure { error ->
                    failed = true
                    message.text = errorText(error)
                    if (error is SdApiException && (error.status in listOf(401, 403, 503) || error.code == "collecting"))
                        invalidate(errorText(error))
                }
                render()
            }
        }
    }

    private fun guard(): Boolean {
        val reason = availability()
        if (reason != null) { invalidate(reason); return false }
        return opened && !destroyed && !closing && !invalidating && !working && !awaitingDestination
    }

    private fun allowed(): Boolean = guard() && client.hasLease

    private fun invalidate(reason: String) {
        blocked = reason
        dialog?.dismiss(); dialog = null
        client.cancel()
        entries.clear()
        nextOffset = null
        if (!invalidating && !closing && !destroyed) {
            invalidating = true
            onBusyChanged(true)
            val id = epoch
            worker.execute {
                runCatching { client.release() }
                handler.post {
                    if (!valid(id)) return@post
                    invalidating = false
                    working = false
                    onBusyChanged(awaitingDestination)
                    render()
                }
            }
        }
        render()
    }

    private fun showCardMenu(anchor: View) {
        if (!allowed()) return
        PopupMenu(context, anchor).apply {
            menu.add("Refresh")
            menu.add("Download folder")
            menu.add("Clear SD card")
            setOnMenuItemClickListener { item ->
                if (allowed()) when (item.title.toString()) {
                    "Refresh" -> load(false)
                    "Download folder" -> save(SdEntry(SdPaths.name(folder), folder, true, 0, 0))
                    "Clear SD card" -> confirmClear()
                }
                true
            }
            show()
        }
    }

    private fun showEntryMenu(entry: SdEntry, anchor: View) {
        if (!allowed()) return
        PopupMenu(context, anchor).apply {
            if (entry.directory) menu.add("Open folder")
            menu.add("Download")
            menu.add("Rename")
            menu.add("Delete")
            setOnMenuItemClickListener { item ->
                if (allowed()) when (item.title.toString()) {
                    "Open folder" -> navigate(entry.path)
                    "Download" -> save(entry)
                    "Rename" -> editName(entry)
                    "Delete" -> confirmDelete(entry)
                }
                true
            }
            show()
        }
    }

    private fun editName(entry: SdEntry?) {
        if (!allowed()) return
        val field = style.field(if (entry == null) "Folder name" else "Name")
        field.edit.setText(entry?.name ?: "")
        field.edit.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        field.edit.setSingleLine(true)
        val padding = LinearLayout(context).apply {
            setPadding(style.dp(24), style.dp(8), style.dp(24), 0)
            addView(field.view, LinearLayout.LayoutParams(-1, -2))
        }
        val alert = MaterialAlertDialogBuilder(context)
            .setTitle(if (entry == null) "Create folder" else "Rename ${if (entry.directory) "folder" else "file"}")
            .setView(padding).setNegativeButton("Cancel", null)
            .setPositiveButton(if (entry == null) "Create" else "Rename", null).create()
        dialog = alert
        alert.setOnShowListener {
            alert.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (!allowed()) { alert.dismiss(); return@setOnClickListener }
                val name = field.edit.text?.toString() ?: ""
                val error = SdPaths.nameError(name)
                val newPath = runCatching { SdPaths.child(folder, name) }.getOrNull()
                if (error != null || newPath == null) {
                    field.view.error = error ?: "This path is too long. Use a shorter name."
                    return@setOnClickListener
                }
                if (entry?.path == newPath) { alert.dismiss(); return@setOnClickListener }
                alert.dismiss()
                runOperation(if (entry == null) "Creating folder…" else "Renaming…",
                    { if (entry == null) client.mkdir(newPath) else client.rename(entry.path, newPath); client.list(folder) }) { page ->
                    entries.clear(); entries.addAll(page.entries); nextOffset = page.nextOffset
                    message.text = if (entry == null) "Folder created." else "Renamed to $name."
                }
            }
        }
        alert.show()
        field.edit.setSelection(field.edit.text?.length ?: 0)
    }

    private fun confirmDelete(entry: SdEntry) {
        if (!allowed()) return
        dialog = MaterialAlertDialogBuilder(context)
            .setTitle("Delete ${if (entry.directory) "folder" else "file"}?")
            .setMessage(if (entry.directory) "Delete ${entry.name} and every file and folder inside it? This cannot be undone."
                else "Delete ${entry.name}? This cannot be undone.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                if (allowed()) runOperation("Deleting ${entry.name}…${if (entry.directory) " Large folders can take a while." else ""}", { client.delete(entry.path); client.list(folder) }) { page ->
                    entries.clear(); entries.addAll(page.entries); nextOffset = page.nextOffset
                    message.text = "Deleted ${entry.name}."
                }
            }.show().apply { getButton(android.app.AlertDialog.BUTTON_POSITIVE).setTextColor(style.danger) }
    }

    private fun confirmClear() {
        if (!allowed()) return
        val field = style.field("Type CLEAR SD CARD")
        field.edit.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        field.edit.setSingleLine(true)
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(24), style.dp(8), style.dp(24), 0)
            addView(style.text(14f, muted = true).apply {
                text = "Every file and folder on this SD card will be permanently deleted. The card remains ready to use."
                setPadding(0, 0, 0, style.dp(12))
            })
            addView(field.view, LinearLayout.LayoutParams(-1, -2))
        }
        val alert = MaterialAlertDialogBuilder(context).setTitle("Clear SD card?")
            .setView(panel).setNegativeButton("Cancel", null).setPositiveButton("Clear SD card", null).create()
        dialog = alert
        alert.setOnShowListener {
            alert.getButton(android.app.AlertDialog.BUTTON_POSITIVE).apply {
                setTextColor(style.danger)
                setOnClickListener {
                    if (!allowed()) { alert.dismiss(); return@setOnClickListener }
                    if (field.edit.text?.toString() != "CLEAR SD CARD") {
                        field.view.error = "Type CLEAR SD CARD exactly to confirm."
                        return@setOnClickListener
                    }
                    alert.dismiss()
                    runOperation("Clearing SD card… Large cards can take a while.", { client.clear(); client.list("/") }) { page ->
                        folder = "/"; entries.clear(); entries.addAll(page.entries); nextOffset = page.nextOffset
                        message.text = "SD card cleared."
                    }
                }
            }
        }
        alert.show()
    }

    private fun save(entry: SdEntry) {
        if (!allowed()) return
        val id = epoch
        val name = if (entry.directory) "${entry.name}.zip" else entry.name
        val mime = if (entry.directory) "application/zip" else when (entry.name.substringAfterLast('.', "").lowercase(Locale.US)) {
            "csv" -> "text/csv"
            "txt", "log" -> "text/plain"
            else -> "application/octet-stream"
        }
        awaitingDestination = true
        onBusyChanged(true)
        message.text = "Choose where to save $name."
        render()
        requestSave(name, mime) { uri ->
            awaitingDestination = false
            if (!valid(id) || closing || destroyed) {
                if (uri != null) cleanAsync(uri)
                return@requestSave
            }
            onBusyChanged(false)
            if (uri == null) { message.text = "Download cancelled."; render(); return@requestSave }
            if (!allowed()) { cleanAsync(uri); render(); return@requestSave }
            transfer.visibility = View.VISIBLE
            transferText.text = "Preparing $name…"
            cancel.text = "Cancel download"
            cancel.isEnabled = true
            runOperation("Downloading $name…", {
                val rateMeter = TransferRateMeter()
                var downloadedBytes = 0L
                try {
                    val rawOutput = context.contentResolver.openOutputStream(uri, "wt")
                        ?: throw IOException("Android could not open the chosen file. Choose a different location.")
                    BufferedOutputStream(rawOutput, 64 * 1024).use { output ->
                        val progress: (SdProgress) -> Unit = { value ->
                            downloadedBytes = value.totalBytes
                            val rate = rateMeter.sample(downloadedBytes)
                            handler.post {
                            if (valid(id) && working) {
                                val percent = if (value.fileBytes > 0) " ${(100L * value.bytes / value.fileBytes).coerceIn(0, 100)}%" else ""
                                transferText.text = "${formatRate(rate)}$percent\n${value.file}\n" +
                                    if (entry.directory) "${value.completedFiles} files, ${formatBytes(value.totalBytes)} total"
                                    else "${formatBytes(value.bytes)} / ${formatBytes(value.fileBytes)}"
                            }
                        } }
                        if (entry.directory) client.downloadFolder(entry.path, output, progress) else client.download(entry, output, progress)
                    }
                } catch (error: Exception) {
                    val cleaned = cleanPartial(uri)
                    if (!cleaned) throw IOException("${errorText(error)} Delete the incomplete $name from the chosen location.", error)
                    throw error
                }
                rateMeter.sample(downloadedBytes) /* Includes final buffered writes to the provider. */
            }) { rate ->
                transfer.visibility = View.GONE
                message.text = "Saved $name to your chosen location." +
                    if (rate > 0) " Average ${formatRate(rate)}." else ""
            }
        }
    }

    private fun cleanPartial(uri: Uri): Boolean = runCatching {
        DocumentsContract.deleteDocument(context.contentResolver, uri)
    }.getOrDefault(false)

    private fun cleanAsync(uri: Uri) {
        if (!worker.isShutdown) worker.execute { cleanPartial(uri) }
        else Thread({ cleanPartial(uri) }, "sd-download-cleanup").apply { isDaemon = true; start() }
    }

    private fun render() {
        val enabled = opened && !busy && blocked == null && client.hasLease
        up.isEnabled = enabled && folder != "/"
        create.isEnabled = enabled
        more.isEnabled = enabled
        list.isEnabled = enabled
        loadMore.isEnabled = enabled
        loadMore.visibility = if (nextOffset != null) View.VISIBLE else View.GONE
        pages.visibility = if (blocked == null && client.hasLease && !(compact && working && transfer.visibility == View.VISIBLE))
            View.VISIBLE else View.GONE
        count.text = "${entries.size} ${if (entries.size == 1) "item" else "items"}${if (nextOffset != null) " shown" else ""}"
        path.text = if (folder == "/") "SD card /" else folder
        path.contentDescription = "Current folder: ${if (folder == "/") "SD card root" else folder}"
        val showEmpty = entries.isEmpty() || blocked != null || !client.hasLease
        emptyScroll.visibility = if (showEmpty) View.VISIBLE else View.GONE
        list.visibility = if (showEmpty) View.GONE else View.VISIBLE
        when {
            blocked != null -> {
                emptyTitle.text = "SD card unavailable"
                emptyBody.text = blocked
                message.text = blocked
                retry.visibility = View.GONE
                back.visibility = View.VISIBLE
            }
            working || invalidating || closing -> {
                emptyTitle.text = if (invalidating || closing) "Closing SD card…" else "Loading files…"
                emptyBody.text = "Your collector and video controls stay separate from file transfers."
                retry.visibility = View.GONE
                back.visibility = View.GONE
            }
            !client.hasLease -> {
                emptyTitle.text = "Open the SD card"
                emptyBody.text = message.text
                retry.visibility = View.VISIBLE
                retry.isEnabled = opened && !busy
                back.visibility = View.VISIBLE
            }
            failed && entries.isEmpty() -> {
                emptyTitle.text = "Files could not be loaded"
                emptyBody.text = message.text
                retry.visibility = View.VISIBLE
                retry.isEnabled = opened && !busy
                back.visibility = View.VISIBLE
            }
            else -> {
                emptyTitle.text = "This folder is empty"
                emptyBody.text = "Create a folder here, or return to collection to record a new session."
                retry.visibility = View.GONE
                back.visibility = View.VISIBLE
            }
        }
        if (!working && !awaitingDestination) transfer.visibility = View.GONE
        adapter.notifyDataSetChanged()
    }

    private fun valid(id: Int) = !destroyed && opened && epoch == id
    private fun errorText(error: Throwable): String = when (error) {
        is SocketTimeoutException -> "The collector did not respond in time. Check Wi-Fi and try again."
        is UnknownServiceException -> "SD card management uses the collector's local Wi-Fi address, 192.168.4.1. Reconnect to CSI-Collector Wi-Fi."
        is InterruptedIOException -> "Download or file action cancelled."
        else -> error.message?.takeIf { it.isNotBlank() } ?: "The action failed. Check the collector connection and try again."
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1_048_576L -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
        bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun formatRate(bytesPerSecond: Double): String = when {
        bytesPerSecond >= 1_000_000.0 -> String.format(Locale.US, "%.2f MB/s", bytesPerSecond / 1_000_000.0)
        bytesPerSecond > 0 -> String.format(Locale.US, "%.0f KB/s", bytesPerSecond / 1000.0)
        else -> "Calculating speed…"
    }

    private inner class EntryAdapter : BaseAdapter() {
        override fun getCount() = entries.size
        override fun getItem(position: Int) = entries[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val entry = getItem(position)
            val row = convertView as? LinearLayout ?: LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = style.dp(72)
                setPadding(style.dp(12), style.dp(8), style.dp(4), style.dp(8))
                background = style.rounded(radius = 12)
                val labels = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(style.text(15f, bold = true).apply { maxLines = 2 })
                    addView(style.text(12f, muted = true).apply { setPadding(0, style.dp(3), 0, 0) })
                }
                addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
                addView(ImageButton(context).apply {
                    setImageResource(android.R.drawable.ic_menu_more)
                    imageTintList = android.content.res.ColorStateList.valueOf(style.muted)
                    val touchBackground = TypedValue()
                    context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, touchBackground, true)
                    if (touchBackground.resourceId != 0) setBackgroundResource(touchBackground.resourceId)
                    minimumWidth = style.dp(48)
                    minimumHeight = style.dp(48)
                }, LinearLayout.LayoutParams(style.dp(48), style.dp(48)))
            }
            val labels = row.getChildAt(0) as LinearLayout
            (labels.getChildAt(0) as TextView).text = entry.name
            (labels.getChildAt(1) as TextView).text = if (entry.directory) "Folder" else formatBytes(entry.size)
            (row.getChildAt(1) as ImageButton).apply {
                contentDescription = "Actions for ${entry.name}"
                isEnabled = opened && !busy && blocked == null && client.hasLease
                setOnClickListener { showEntryMenu(entry, this) }
            }
            row.contentDescription = "${entry.name}, ${if (entry.directory) "folder" else formatBytes(entry.size)}"
            return row
        }
    }
}
