package com.scanx.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.concurrent.Executors

/** Settings > Backup and sync: where encrypted backups go, the password, automatic backup, Wi-Fi transfer. */
class SyncActivity : LockedActivity() {

    private val io = Executors.newSingleThreadExecutor()
    private val dp get() = resources.displayMetrics.density
    private lateinit var segments: List<MaterialButton>
    private lateinit var folderRow: View
    private lateinit var folderName: TextView
    private lateinit var webdavBox: View
    private lateinit var url: EditText
    private lateinit var user: EditText
    private lateinit var pass: EditText
    private lateinit var passwordState: TextView
    private lateinit var passwordBtn: MaterialButton
    private lateinit var autoSwitch: MaterialSwitch
    private lateinit var unmeteredSwitch: MaterialSwitch
    private lateinit var lastState: TextView
    private lateinit var backupBtn: MaterialButton
    private lateinit var restoreBtn: MaterialButton
    private var working = false

    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            Sync.folder(this)?.takeIf { it != uri }?.let { old ->
                try { contentResolver.releasePersistableUriPermission(old, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (_: Exception) {}
            }
            Sync.setFolder(this, uri)
            Sync.setTarget(this, Sync.FOLDER)
        } catch (_: Exception) {
            toast(R.string.sync_err_folder)
        }
        refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sync)
        findViewById<View>(R.id.backBtn).setOnClickListener { finish() }
        segments = listOf(R.id.targetNone, R.id.targetFolder, R.id.targetWebdav).map { findViewById(it) }
        folderRow = findViewById(R.id.folderRow)
        folderName = findViewById(R.id.folderName)
        webdavBox = findViewById(R.id.webdavBox)
        url = findViewById(R.id.webdavUrl)
        user = findViewById(R.id.webdavUser)
        pass = findViewById(R.id.webdavPass)
        passwordState = findViewById(R.id.passwordState)
        passwordBtn = findViewById(R.id.passwordBtn)
        autoSwitch = findViewById(R.id.autoSwitch)
        unmeteredSwitch = findViewById(R.id.unmeteredSwitch)
        lastState = findViewById(R.id.lastState)
        backupBtn = findViewById(R.id.backupNowBtn)
        restoreBtn = findViewById(R.id.restoreBtn)

        val targets = listOf(Sync.NONE, Sync.FOLDER, Sync.WEBDAV)
        segments.forEachIndexed { i, b ->
            Motion.press(b)
            b.setOnClickListener {
                if (targets[i] == Sync.FOLDER && Sync.folder(this) == null) chooseFolder()
                else { Sync.setTarget(this, targets[i]); refresh() }
            }
        }
        findViewById<View>(R.id.chooseFolderBtn).setOnClickListener { chooseFolder() }
        url.setText(Sync.webdavUrl(this))
        user.setText(Sync.webdavUser(this))
        if (Secrets.has(this, Sync.WEBDAV_PASSWORD)) pass.hint = getString(R.string.sync_webdav_password_saved)
        findViewById<View>(R.id.webdavSaveBtn).setOnClickListener { saveWebdav()?.let { toast(R.string.sync_saved) } }
        findViewById<View>(R.id.webdavTestBtn).setOnClickListener { testWebdav() }
        passwordBtn.setOnClickListener { askNewPassword() }
        autoSwitch.isChecked = Sync.auto(this)
        unmeteredSwitch.isChecked = Sync.unmeteredOnly(this)
        autoSwitch.setOnCheckedChangeListener { sw, on ->
            if (on && !Sync.ready(this)) {
                sw.isChecked = false
                toast(R.string.sync_not_ready)
                return@setOnCheckedChangeListener
            }
            Sync.setAuto(this, on)
            refresh()
        }
        unmeteredSwitch.setOnCheckedChangeListener { _, on -> Sync.setUnmeteredOnly(this, on) }
        backupBtn.setOnClickListener { backupNow() }
        restoreBtn.setOnClickListener { restore(null) }
        findViewById<View>(R.id.wifiBtn).setOnClickListener { startActivity(Intent(this, WifiTransferActivity::class.java)) }
        Motion.press(backupBtn, restoreBtn)
        refresh()
    }

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }

    private fun toast(res: Int) = Toast.makeText(this, res, Toast.LENGTH_SHORT).show()
    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun chooseFolder() {
        try {
            Lock.expectingReturn = true
            folderPicker.launch(Sync.folder(this))
        } catch (_: Exception) {
            toast(R.string.error_generic)
        }
    }

    private fun refresh() {
        val t = Sync.target(this)
        Sheets.segment(segments, listOf(Sync.NONE, Sync.FOLDER, Sync.WEBDAV).indexOf(t).coerceAtLeast(0))
        folderRow.visibility = if (t == Sync.FOLDER) View.VISIBLE else View.GONE
        webdavBox.visibility = if (t == Sync.WEBDAV) View.VISIBLE else View.GONE
        val tree = Sync.folder(this)
        folderName.text = getString(R.string.sync_folder_none)
        if (tree != null) io.execute {
            val name = Sync.folderName(this, tree)
            runOnUiThread { if (!isDestroyed) folderName.text = name }
        }
        val hasPw = Sync.hasPassword(this)
        passwordState.setText(if (hasPw) R.string.sync_password_set else R.string.sync_password_missing)
        passwordBtn.setText(if (hasPw) R.string.sync_change_password else R.string.sync_set_password)
        val on = t != Sync.NONE
        backupBtn.isEnabled = on && !working
        restoreBtn.isEnabled = on && !working
        if (!working) {
            val last = Sync.lastBackup(this)
            val error = Sync.lastError(this)
            lastState.text = buildString {
                append(if (last > 0) getString(R.string.sync_last, Sync.formatDate(last)) else getString(R.string.sync_never))
                if (error.isNotEmpty()) append("\n").append(getString(R.string.sync_last_failed, error))
            }
        }
    }

    private fun saveWebdav(): Boolean? {
        val u = url.text.toString().trim()
        if (!u.startsWith("https://", ignoreCase = true)) {
            toast(R.string.sync_err_https)
            return null
        }
        val p = pass.text.toString()
        Sync.setWebdav(this, u, user.text.toString(), p.ifEmpty { null })
        if (p.isNotEmpty()) {
            pass.setText("")
            pass.hint = getString(R.string.sync_webdav_password_saved)
        }
        Sync.schedule(this)
        return true
    }

    private fun testWebdav() {
        saveWebdav() ?: return
        toast(R.string.sync_testing)
        io.execute {
            val error = try { Sync.testWebdav(this); null } catch (e: Exception) { Sync.describe(this, e) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (error == null) toast(R.string.sync_test_ok) else toast(error)
            }
        }
    }

    private fun passwordFields(confirm: Boolean): Pair<LinearLayout, List<EditText>> {
        fun field(hint: Int) = EditText(this).apply {
            setHint(hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val fields = if (confirm) listOf(field(R.string.sync_password_hint), field(R.string.protect_confirm_hint))
        else listOf(field(R.string.sync_password_hint))
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * dp).toInt(), (8 * dp).toInt(), (24 * dp).toInt(), 0)
            fields.forEach { addView(it) }
        }
        return box to fields
    }

    private fun askNewPassword() {
        val (box, fields) = passwordFields(confirm = true)
        val dialog: AlertDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.sync_set_password)
            .setMessage(R.string.sync_password_explain)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok, null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val pw = fields[0].text.toString()
            if (pw.length < 8) { toast(R.string.sync_password_short); return@setOnClickListener }
            if (pw != fields[1].text.toString()) { toast(R.string.protect_mismatch); return@setOnClickListener }
            if (!Secrets.put(this, Sync.PASSWORD, pw)) { toast(R.string.error_generic); return@setOnClickListener }
            dialog.dismiss()
            Sync.schedule(this)
            refresh()
        }
    }

    private fun setWorking(on: Boolean, label: Int = 0) {
        working = on
        if (on) lastState.setText(label)
        refresh()
    }

    private fun backupNow() {
        if (Sync.target(this) == Sync.WEBDAV) saveWebdav() ?: return
        if (!Sync.ready(this)) { toast(R.string.sync_not_ready); return }
        setWorking(true, R.string.backup_working)
        io.execute {
            val error = try { Sync.backupNow(this); null } catch (e: Throwable) { Sync.describe(this, e) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                setWorking(false)
                if (error == null) toast(R.string.backup_done) else toast(error)
            }
        }
    }

    /** Restores the newest backup; asks for the password when none is saved or the saved one fails. */
    private fun restore(typed: String?) {
        val password = typed ?: Secrets.get(this, Sync.PASSWORD)
        if (password == null) { askRestorePassword(); return }
        if (typed == null) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.sync_restore)
                .setMessage(R.string.sync_restore_confirm)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.sync_restore) { _, _ -> runRestore(password) }
                .show()
        } else runRestore(password)
    }

    private fun runRestore(password: String) {
        setWorking(true, R.string.restore_working)
        io.execute {
            var wrong = false
            val outcome: Any = try {
                Sync.restoreLatest(this, password)
            } catch (e: SecureBackup.WrongPasswordException) {
                wrong = true; ""
            } catch (e: Throwable) {
                Sync.describe(this, e)
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                setWorking(false)
                when {
                    wrong -> { toast(R.string.sync_err_password); askRestorePassword() }
                    outcome is Int -> toast(resources.getQuantityString(R.plurals.restored, outcome, outcome))
                    else -> toast(outcome.toString())
                }
            }
        }
    }

    private fun askRestorePassword() {
        val (box, fields) = passwordFields(confirm = false)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.sync_restore)
            .setMessage(R.string.sync_restore_password)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.sync_restore) { _, _ ->
                val pw = fields[0].text.toString()
                if (pw.isNotEmpty()) restore(pw)
            }
            .show()
    }
}
