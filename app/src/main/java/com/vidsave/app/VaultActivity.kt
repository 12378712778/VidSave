package com.vidsave.app

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.vidsave.app.databinding.ActivityVaultBinding
import com.vidsave.app.databinding.ItemVaultBinding
import com.vidsave.app.util.HistoryStore
import com.vidsave.app.util.VaultAuth
import com.vidsave.app.util.VaultCrypto
import com.vidsave.app.util.VaultStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 私密空间。文件用 Keystore 里的 AES-256-GCM 密钥加密，存在应用专属目录，
 * 其他应用（含文件管理器、相册）都看不到。
 *
 * 门禁有两条路：密码 和 指纹，任选其一。
 * 密码是保底（一定可用、一定可恢复），指纹是快捷方式。
 */
class VaultActivity : AppCompatActivity() {

    private lateinit var b: ActivityVaultBinding
    private lateinit var adapter: Adapter

    private var configured = false
    private var biometricOk = false

    private var unlocked = false
    private var leavingForPlayer = false
    private var autoPrompted = false
    private var authBusy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityVaultBinding.inflate(layoutInflater)
        setContentView(b.root)

        adapter = Adapter()
        b.list.layoutManager = LinearLayoutManager(this)
        b.list.adapter = adapter

        b.tvLockBack.setOnClickListener { finish() }
        b.tvBack.setOnClickListener { finish() }
        b.btnUnlock.setOnClickListener { onPrimary() }
        b.btnFingerprint.setOnClickListener { askFingerprint() }
        b.tvForgot.setOnClickListener { confirmWipe() }

        val ime = android.widget.TextView.OnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                onPrimary()
                true
            } else {
                false
            }
        }
        b.etPwd.setOnEditorActionListener(ime)
        b.etPwd2.setOnEditorActionListener(ime)

        b.tvLockNow.setOnClickListener {
            if (VaultAuth.isConfigured(this)) lock() else showLockScreen()
        }

        configured = VaultAuth.isConfigured(this)
        if (configured) {
            showLockScreen()
        } else {
            // 门禁是可选的。没设密码也照样能用，只是不验证身份
            enterVault()
        }
    }

    override fun onResume() {
        super.onResume()
        leavingForPlayer = false
        if (unlocked) refresh()
    }

    override fun onPause() {
        super.onPause()
        // 切后台自动上锁；跳去播放页不算，否则每看一个都要重新验一次
        if (unlocked && !isChangingConfigurations && !leavingForPlayer) lock()
    }

    // ---------------------------------------------------------------- 锁屏

    private fun canBiometric(): Boolean =
        BiometricManager.from(this)
            .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) ==
            BiometricManager.BIOMETRIC_SUCCESS

    private fun showLockScreen() {
        unlocked = false
        b.contentView.visibility = View.GONE
        b.lockView.visibility = View.VISIBLE

        configured = VaultAuth.isConfigured(this)
        biometricOk = canBiometric()

        if (!VaultCrypto.isAvailable()) {
            b.tvLockTitle.text = "这台设备不支持"
            b.tvLockHint.text = "系统 Keystore 不可用，无法建立加密空间。"
            b.btnUnlock.visibility = View.GONE
            b.btnFingerprint.visibility = View.GONE
            b.layoutPwd.visibility = View.GONE
            b.layoutPwd2.visibility = View.GONE
            b.tvForgot.visibility = View.GONE
            return
        }

        if (!configured) {
            renderSetup(false)
        } else if (!VaultAuth.hasPassword(this)) {
            // 从 1.3.1 纯指纹模式升级上来的：有容器但没密码，补一个
            renderSetup(true)
        } else {
            renderUnlock()
        }
    }

    /** 首次进入：设密码（可选，设了才有门禁） */
    private fun renderSetup(upgrading: Boolean) {
        b.tvLockTitle.text = if (upgrading) "补一个密码" else "设置密码保护"
        b.tvLockHint.text = when {
            upgrading -> "这个保险库是旧版本建的，还没有密码。设一个 —— 文件都在，不会被清掉。"
            biometricOk -> "设了密码之后，进来要验证密码或指纹。不设也能用，只是别人拿到手机点开就能看。"
            else -> "设了密码之后，进来要验证。不设也能用，只是别人拿到手机点开就能看。"
        }
        b.layoutPwd.visibility = View.VISIBLE
        b.layoutPwd2.visibility = View.VISIBLE
        b.btnUnlock.visibility = View.VISIBLE
        b.btnUnlock.text = if (upgrading) "保存密码" else "设置密码"
        b.btnFingerprint.visibility = View.GONE
        b.tvForgot.visibility = View.GONE
    }

    /** 已经建过：密码框 + 指纹按钮，两条路都摆在明面上 */
    private fun renderUnlock() {
        b.tvLockTitle.text = "私密空间"
        b.tvLockHint.text = if (biometricOk) {
            "指纹或密码，任选一种。"
        } else {
            "输密码进入。"
        }

        b.layoutPwd.visibility = View.VISIBLE
        b.layoutPwd2.visibility = View.GONE
        b.btnUnlock.visibility = View.VISIBLE
        b.btnUnlock.text = "用密码解锁"
        b.btnFingerprint.visibility = if (biometricOk) View.VISIBLE else View.GONE
        b.tvForgot.text = "清空重来"
        b.tvForgot.visibility = View.VISIBLE

        if (biometricOk && !autoPrompted) {
            // 等一下再弹，让用户先看见界面
            autoPrompted = true
            b.lockView.postDelayed({ askFingerprint() }, 450)
        }
    }

    // ---------------------------------------------------------------- 交互

    private fun onPrimary() {
        if (authBusy) return
        // 全新，或者从没密码的旧版本升级上来 —— 都是设密码
        val needSetup = !configured || !VaultAuth.hasPassword(this)
        if (needSetup) createWithPassword() else unlockWithPassword()
    }

    private fun createWithPassword() {
        val pwd = b.etPwd.text?.toString().orEmpty()
        val pwd2 = b.etPwd2.text?.toString().orEmpty()

        if (pwd.isEmpty()) {
            toast("先设一个密码")
            return
        }
        VaultAuth.checkStrength(pwd)?.let {
            toast(it)
            return
        }
        if (pwd != pwd2) {
            toast("两次输入不一致")
            b.etPwd2.setText("")
            return
        }

        authBusy = true
        b.btnUnlock.isEnabled = false
        lifecycleScope.launch {
            try {
                // 12 万次 PBKDF2 派生放到计算线程，避免卡住主线程
                withContext(Dispatchers.Default) {
                    VaultAuth.setPassword(this@VaultActivity, pwd)
                }
                configured = true
                toast("已创建。密码记牢，忘了只能清空")
                enterVault()
            } finally {
                authBusy = false
                b.btnUnlock.isEnabled = true
            }
        }
    }

    private fun unlockWithPassword() {
        val pwd = b.etPwd.text?.toString().orEmpty()
        if (pwd.isEmpty()) {
            toast("先输密码")
            return
        }
        authBusy = true
        b.btnUnlock.isEnabled = false
        lifecycleScope.launch {
            try {
                val ok = withContext(Dispatchers.Default) {
                    VaultAuth.verify(this@VaultActivity, pwd)
                }
                if (ok) {
                    enterVault()
                } else {
                    val fails = VaultAuth.failCount(this@VaultActivity)
                    toast("密码不对" + if (fails >= 3) "（已错 $fails 次）" else "")
                    b.etPwd.setText("")
                }
            } finally {
                authBusy = false
                b.btnUnlock.isEnabled = true
            }
        }
    }

    private fun askFingerprint() {
        if (!biometricOk) {
            toast("这台设备没有可用的指纹")
            return
        }

        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    enterVault()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    when (errorCode) {
                        BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                        BiometricPrompt.ERROR_USER_CANCELED,
                        BiometricPrompt.ERROR_CANCELED -> {
                            // 用户自己取消 —— 那就走密码
                        }

                        BiometricPrompt.ERROR_NO_BIOMETRICS -> {
                            biometricOk = false
                            b.btnFingerprint.visibility = View.GONE
                            toast("系统里没有可用指纹，用密码进")
                        }

                        else -> toast(errString.toString())
                    }
                }
            }
        )

        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("解锁私密空间")
            .setSubtitle("也可以取消，改用密码")
            .setNegativeButtonText("用密码")
            .setConfirmationRequired(false)
            .build()

        runCatching { prompt.authenticate(info) }
            .onFailure { toast("指纹不可用：" + (it.message ?: "")) }
    }

    private fun enterVault() {
        unlocked = true
        autoPrompted = false
        b.etPwd.setText("")
        b.etPwd2.setText("")
        b.lockView.visibility = View.GONE
        b.contentView.visibility = View.VISIBLE
        b.tvLockNow.text = if (VaultAuth.isConfigured(this)) "锁定" else "设密码"
        refresh()
    }

    private fun lock() {
        if (!VaultAuth.isConfigured(this)) return

        unlocked = false
        autoPrompted = false
        lifecycleScope.launch(Dispatchers.IO) {
            VaultStore.cleanTmp(this@VaultActivity)
        }
        showLockScreen()
    }

    private fun confirmWipe() {
        AlertDialog.Builder(this)
            .setTitle("清空私密空间？")
            .setMessage(
                "会删掉里面所有视频，并且一并清掉密码和（如果有的话）遗留的加密密钥。\n\n" +
                    "这一步不可恢复。"
            )
            .setPositiveButton("确定清空") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        VaultStore.wipeEverything(this@VaultActivity)
                    }
                    configured = false
                    autoPrompted = false
                    showLockScreen()
                    toast("已清空")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------------------------------------------------------- 列表

    private fun refresh() {
        val items = VaultStore.all(this)
        adapter.submit(items)

        b.tvEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        b.list.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE

        val totalBytes = items.sumOf { it.sizeBytes }
        b.tvSummary.text = if (items.isEmpty()) {
            "存放在应用专属目录，其他应用和相册都看不到"
        } else {
            "${items.size} 个 · 共 ${HistoryStore.humanSize(totalBytes)}"
        }
    }

    /**
     * 播放。直接把 id 甩给播放器 —— 明文文件秒开，加密的由播放器按需解密。
     */
    private fun play(item: VaultStore.Item) {
        leavingForPlayer = true
        startActivity(
            Intent(this, VaultPlayerActivity::class.java).apply {
                putExtra(VaultPlayerActivity.EXTRA_MEDIA_ID, item.id)
                putExtra(VaultPlayerActivity.EXTRA_TITLE, item.name)
            }
        )
    }

    private fun showItemMenu(item: VaultStore.Item) {
        val options = arrayOf("导出到下载目录", "删除")
        AlertDialog.Builder(this)
            .setTitle(item.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> exportItem(item)
                    1 -> confirmDelete(item)
                }
            }
            .show()
    }

    private fun exportItem(item: VaultStore.Item) {
        lifecycleScope.launch {
            toast("正在解密导出…")
            val uri = VaultStore.exportToDownloads(this@VaultActivity, item)
            toast(if (uri != null) "已导出到 下载/VidSave" else "导出失败")
        }
    }

    private fun confirmDelete(item: VaultStore.Item) {
        AlertDialog.Builder(this)
            .setTitle("删掉这个文件？")
            .setMessage("${item.name}\n\n密文会直接删除，不可恢复。")
            .setPositiveButton("删除") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        VaultStore.delete(this@VaultActivity, item)
                    }
                    refresh()
                    toast("已删除")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- Adapter

    private inner class Adapter : RecyclerView.Adapter<Adapter.Holder>() {

        private val data = ArrayList<VaultStore.Item>()

        fun submit(items: List<VaultStore.Item>) {
            val old = ArrayList(data)
            data.clear()
            data.addAll(items)
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize(): Int = old.size
                override fun getNewListSize(): Int = data.size
                override fun areItemsTheSame(o: Int, n: Int): Boolean = old[o].id == data[n].id
                override fun areContentsTheSame(o: Int, n: Int): Boolean = old[o] == data[n]
            })
            diff.dispatchUpdatesTo(this)
        }

        inner class Holder(val v: ItemVaultBinding) : RecyclerView.ViewHolder(v.root) {
            fun bind(item: VaultStore.Item) {
                v.tvName.text = item.name
                v.tvMeta.text = "${item.sizeText()} · ${item.timeText()}"

                v.btnPlay.setOnClickListener { play(item) }
                v.root.setOnClickListener { play(item) }
                v.root.setOnLongClickListener {
                    showItemMenu(item)
                    true
                }
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(ItemVaultBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount(): Int = data.size

        override fun onBindViewHolder(holder: Holder, position: Int) =
            holder.bind(data[position])
    }
}
