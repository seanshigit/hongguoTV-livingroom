// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.*
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.hongguotv.core.EpisodeTarget
import com.hongguotv.core.PhoneSearchServer
import com.hongguotv.core.LibraryTransferServer
import com.hongguotv.core.BackupData
import com.hongguotv.core.QrChallenge
import com.hongguotv.core.QrLoginResult
import java.net.Inet4Address
import java.util.concurrent.Executors

/** Native modal controls kept separate from catalog/player navigation. */
class TvTools(private val activity: Activity) {
    private val main=Handler(Looper.getMainLooper())
    private val worker=Executors.newSingleThreadExecutor()
    private var dialog: AlertDialog?=null
    private var dialogCleanup: (() -> Unit)?=null
    private var accountRefresh: (() -> Unit)?=null
    val showing: Boolean get()=dialog?.isShowing==true
    private var phone: java.io.Closeable?=null
    private fun dp(value: Int)=(value*activity.resources.displayMetrics.density).toInt()
    private fun label(value: String,size: Float=17f)=TextView(activity).apply { text=value; textSize=size; setTextColor(TvStyle.text); setPadding(dp(8),dp(4),dp(8),dp(4)) }
    private fun column()=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(16),dp(4),dp(16),dp(8)) }
    private fun styleDialogWindowAndButtons(next: AlertDialog) {
        next.window?.setBackgroundDrawable(TvStyle.sheetBackground(activity))
        listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL).forEach { which ->
            val btn = next.getButton(which) ?: return@forEach
            if (btn.visibility != View.VISIBLE) return@forEach
            btn.background = TvStyle.dialogActionBackground(activity)
            btn.backgroundTintList = null
            btn.stateListAnimator = null
            btn.isAllCaps = false
            btn.setTextColor(TvStyle.accentFocusTextColor())
            btn.minHeight = dp(44)
            btn.textSize = TvStyle.TEXT_CONTROL_SP
            btn.isFocusable = true
            btn.isFocusableInTouchMode = true
            btn.setPadding(dp(18), dp(10), dp(18), dp(10))
            (btn.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.marginStart = dp(8)
                btn.layoutParams = lp
            }
            btn.setOnFocusChangeListener { _, focused ->
                TvStyle.applyFocusElevation(btn, focused)
                btn.setTypeface(null, if (focused) Typeface.BOLD else Typeface.NORMAL)
            }
            TvStyle.applyFocusElevation(btn, btn.isFocused)
            btn.setTypeface(null, if (btn.isFocused) Typeface.BOLD else Typeface.NORMAL)
        }
    }
    internal fun styleDialog(next: AlertDialog) = styleDialogWindowAndButtons(next)
    private fun modalButton(
        title: String,
        primary: Boolean = false,
        onFocusHint: (() -> Unit)? = null,
        onClick: () -> Unit,
    ): TextView = TextView(activity).apply {
        id = View.generateViewId()
        text = title
        textSize = TvStyle.TEXT_CONTROL_SP
        gravity = Gravity.CENTER
        minHeight = dp(46)
        setPadding(dp(16), dp(11), dp(16), dp(11))
        isFocusable = true
        isFocusableInTouchMode = true
        background = TvStyle.dialogActionBackground(activity, normalFill = if (primary) TvStyle.raised else TvStyle.surface)
        setTextColor(TvStyle.accentFocusTextColor())
        setTypeface(null, if (primary) Typeface.BOLD else Typeface.NORMAL)
        setOnFocusChangeListener { _, focused ->
            TvStyle.applyFocusElevation(this, focused)
            setTypeface(null, if (focused || primary) Typeface.BOLD else Typeface.NORMAL)
            if (focused) onFocusHint?.invoke()
        }
        setOnClickListener { onClick() }
    }
    private fun open(next: AlertDialog, anchor: View?, onClose: () -> Unit = {}) {
        dialog?.let { previous ->
            dialog=null
            phone?.close(); phone=null
            val cleanup=dialogCleanup; dialogCleanup=null
            cleanup?.invoke(); previous.dismiss()
        }
        dialog=next; dialogCleanup=onClose
        next.setOnDismissListener {
            if(dialog===next) {
                phone?.close(); phone=null; dialog=null
                val cleanup=dialogCleanup; dialogCleanup=null; cleanup?.invoke()
                if(anchor?.isAttachedToWindow==true) anchor.requestFocus()
            }
        }
        next.show()
        styleDialogWindowAndButtons(next)
    }
    fun close() { dialog?.dismiss(); phone?.close(); phone=null }
    fun destroy() { close(); worker.shutdownNow() }
    fun info(title: String,message: String,anchor: View?) = open(AlertDialog.Builder(activity).setTitle(title).setMessage(message).setPositiveButton("知道了",null).create(),anchor)
    fun refreshAccount() { accountRefresh?.invoke() }

    fun account(manager: OfficialAccountManager, anchor: View?) {
        val current = manager.status()
        if (current.signedIn) {
            val root = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(22), dp(20), dp(22), dp(20))
                clipToPadding = false
                clipChildren = false
            }
            val header = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            header.addView(
                TextView(activity).apply {
                    text = "红果账号"
                    textSize = TvStyle.TEXT_HEADING_SP
                    setTextColor(TvStyle.text)
                    setTypeface(null, Typeface.BOLD)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            val userBadge = TextView(activity).apply {
                text = "已登录：${current.name}"
                textSize = TvStyle.TEXT_META_SP
                setTextColor(TvStyle.accent)
                setTypeface(null, Typeface.BOLD)
                background = TvStyle.chipBackground(activity, highlighted = true)
                setPadding(dp(12), dp(6), dp(12), dp(6))
            }
            header.addView(
                userBadge,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(12)
                },
            )
            root.addView(header)

            val statusCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = TvStyle.panelBackground(activity)
                setPadding(dp(14), dp(14), dp(14), dp(14))
            }
            val summary = TextView(activity).apply {
                text = "云端收藏 ${current.favoritesCount} 部 · 观看记录 ${current.historyCount} 部"
                textSize = TvStyle.TEXT_CONTROL_SP
                setTextColor(TvStyle.text)
            }
            val status = TextView(activity).apply {
                textSize = TvStyle.TEXT_META_SP
                setTextColor(if (current.syncing) TvStyle.accent else TvStyle.muted)
            }
            statusCard.addView(summary)
            statusCard.addView(
                status,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(6)
                },
            )
            root.addView(
                statusCard,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(14)
                },
            )

            val focusHint = TextView(activity).apply {
                text = "当前选中：立即同步 · 按确认立即同步云端收藏与观看记录"
                textSize = TvStyle.TEXT_META_SP
                setTextColor(TvStyle.accent)
            }

            lateinit var next: AlertDialog
            val syncBtn = modalButton(
                title = if (current.syncing) "正在同步…" else "立即同步",
                primary = true,
                onFocusHint = {
                    val activeLabel = if (manager.status().syncing) "正在同步…" else "立即同步"
                    focusHint.text = "当前选中：$activeLabel · 按确认立即同步云端收藏与观看记录"
                },
            ) { manager.requestSync() }
            val mergeBtn = modalButton(
                title = "合并本机记录",
                onFocusHint = { focusHint.text = "当前选中：合并本机记录 · 将登录前本机收藏与进度并入当前账号" },
            ) {
                confirm("合并登录前的本机记录", "较新的本机观看进度与本机收藏会合并到当前红果账号，并在同步时上传。", anchor) {
                    val count = runCatching { manager.importGuest() }.getOrNull()
                    Toast.makeText(activity, if (count == null) "记录无法合并，请稍后重试" else "已合并 $count 条本机记录", Toast.LENGTH_LONG).show()
                }
            }
            val logoutBtn = modalButton(
                title = "退出登录",
                onFocusHint = { focusHint.text = "当前选中：退出登录 · 退出后恢复显示本机收藏与观看记录" },
            ) {
                confirm("退出红果账号", "退出后恢复显示本机收藏与记录；该账号的待同步变更保留在本机。", anchor) {
                    manager.logout { ok -> Toast.makeText(activity, if (ok) "已退出红果账号" else "退出未完成，请重试", Toast.LENGTH_LONG).show() }
                }
            }
            val closeBtn = modalButton(
                title = "关闭",
                onFocusHint = { focusHint.text = "当前选中：关闭 · 按确认返回设置" },
            ) { next.dismiss() }

            val actions = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                clipToPadding = false
                clipChildren = false
            }
            actions.addView(syncBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            actions.addView(
                mergeBtn,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(10) },
            )
            actions.addView(
                logoutBtn,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(10) },
            )
            root.addView(
                actions,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(16)
                },
            )

            val footer = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                clipToPadding = false
                clipChildren = false
            }
            footer.addView(focusHint, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            footer.addView(
                closeBtn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(12)
                },
            )
            root.addView(
                footer,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(16)
                },
            )

            syncBtn.nextFocusLeftId = syncBtn.id
            syncBtn.nextFocusRightId = mergeBtn.id
            syncBtn.nextFocusUpId = syncBtn.id
            syncBtn.nextFocusDownId = closeBtn.id
            mergeBtn.nextFocusLeftId = syncBtn.id
            mergeBtn.nextFocusRightId = logoutBtn.id
            mergeBtn.nextFocusUpId = mergeBtn.id
            mergeBtn.nextFocusDownId = closeBtn.id
            logoutBtn.nextFocusLeftId = mergeBtn.id
            logoutBtn.nextFocusRightId = logoutBtn.id
            logoutBtn.nextFocusUpId = logoutBtn.id
            logoutBtn.nextFocusDownId = closeBtn.id
            closeBtn.nextFocusLeftId = closeBtn.id
            closeBtn.nextFocusRightId = closeBtn.id
            closeBtn.nextFocusUpId = syncBtn.id
            closeBtn.nextFocusDownId = closeBtn.id

            fun refresh() {
                val state = manager.status()
                userBadge.text = "已登录：${state.name}"
                summary.text = "云端收藏 ${state.favoritesCount} 部 · 观看记录 ${state.historyCount} 部"
                status.text = state.message + if (state.pending > 0) " · 待同步 ${state.pending} 条" else ""
                status.setTextColor(if (state.syncing) TvStyle.accent else TvStyle.muted)
                syncBtn.text = if (state.syncing) "正在同步…" else "立即同步"
                if (syncBtn.isFocused) {
                    focusHint.text = "当前选中：${syncBtn.text} · 按确认立即同步云端收藏与观看记录"
                }
            }

            val container = ScrollView(activity).apply {
                isFocusable = false
                isFocusableInTouchMode = false
                isFillViewport = true
                addView(root)
            }
            next = AlertDialog.Builder(activity).setView(container).create()
            open(next, anchor) { accountRefresh = null }
            next.window?.setLayout(
                (activity.resources.displayMetrics.widthPixels * 0.64f).toInt().coerceAtMost(dp(660)),
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            accountRefresh = ::refresh
            refresh()
            syncBtn.requestFocus()
            syncBtn.post { if (dialog === next && next.isShowing) syncBtn.requestFocus() }
            return
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(20), dp(22), dp(20))
            clipToPadding = false
            clipChildren = false
        }
        root.addView(
            TextView(activity).apply {
                text = "扫码登录红果账号"
                textSize = TvStyle.TEXT_HEADING_SP
                setTextColor(TvStyle.text)
                setTypeface(null, Typeface.BOLD)
            },
        )
        root.addView(
            TextView(activity).apply {
                text = "请打开手机红果短剧 App，使用扫一扫并在手机上确认登录，同步云端收藏（含收藏夹）与观看历史。"
                textSize = TvStyle.TEXT_CONTROL_SP
                setTextColor(TvStyle.muted)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            },
        )
        val image = ImageView(activity).apply {
            contentDescription = "红果账号登录二维码"
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = TvStyle.shape(activity, TvStyle.text, TvStyle.outline, radius = TvStyle.RADIUS_MD, borderDp = TvStyle.HAIRLINE_DP)
        }
        root.addView(
            image,
            LinearLayout.LayoutParams(dp(212), dp(212)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(14)
            },
        )
        val status = TextView(activity).apply {
            text = "正在获取二维码…"
            textSize = TvStyle.TEXT_CONTROL_SP
            setTextColor(TvStyle.muted)
            gravity = Gravity.CENTER
        }
        val statusPanel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = TvStyle.panelBackground(activity)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            addView(status)
        }
        root.addView(
            statusPanel,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(14)
            },
        )
        val focusHint = TextView(activity).apply {
            text = "当前选中：关闭 · 扫码成功后将自动进入同步管理"
            textSize = TvStyle.TEXT_META_SP
            setTextColor(TvStyle.accent)
        }

        lateinit var next: AlertDialog
        lateinit var refreshBtn: TextView
        var preferRefreshFocus = false
        fun focusRefresh() {
            preferRefreshFocus = true
            if (dialog === next && next.isShowing) refreshBtn.requestFocus()
        }
        fun start() {
            preferRefreshFocus = false
            image.setImageDrawable(null)
            status.text = "正在获取二维码…"
            status.setTextColor(TvStyle.muted)
            manager.startQr(object : OfficialAccountManager.QrEvents {
                override fun challenge(value: QrChallenge) {
                    val bitmap = BitmapFactory.decodeByteArray(value.png, 0, value.png.size)
                    if (bitmap == null) {
                        status.text = "二维码图片无效，请刷新"
                        status.setTextColor(TvStyle.accent)
                        focusRefresh()
                    } else {
                        image.setImageBitmap(bitmap)
                        status.text = "请用红果 App 扫码，并在手机上确认"
                        status.setTextColor(TvStyle.text)
                    }
                }
                override fun state(value: QrLoginResult) {
                    status.text = when (value) {
                        QrLoginResult.WAITING -> "请用红果 App 扫码，并在手机上确认"
                        QrLoginResult.SCANNED -> "已扫码，请在手机上确认登录"
                        QrLoginResult.EXPIRED -> "二维码已过期，请刷新"
                        QrLoginResult.CANCELLED -> "手机端已取消，请刷新"
                        QrLoginResult.SIGNED_IN -> "登录成功"
                    }
                    status.setTextColor(if (value == QrLoginResult.WAITING) TvStyle.text else TvStyle.accent)
                    if (value == QrLoginResult.EXPIRED || value == QrLoginResult.CANCELLED) focusRefresh()
                }
                override fun failed(message: String) {
                    status.text = message
                    status.setTextColor(TvStyle.accent)
                    focusRefresh()
                }
                override fun signedIn(name: String) {
                    if (dialog === next) { next.dismiss(); account(manager, anchor) }
                }
            })
        }

        refreshBtn = modalButton(
            title = "刷新二维码",
            primary = true,
            onFocusHint = { focusHint.text = "当前选中：刷新二维码 · 按确认重新获取登录二维码" },
        ) { start() }
        val closeBtn = modalButton(
            title = "关闭",
            onFocusHint = { focusHint.text = "当前选中：关闭 · 按确认返回设置" },
        ) { next.dismiss() }

        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipToPadding = false
            clipChildren = false
        }
        footer.addView(focusHint, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        footer.addView(
            refreshBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(12)
            },
        )
        footer.addView(
            closeBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(10)
            },
        )
        root.addView(
            footer,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(16)
            },
        )

        refreshBtn.nextFocusLeftId = refreshBtn.id
        refreshBtn.nextFocusRightId = closeBtn.id
        refreshBtn.nextFocusUpId = refreshBtn.id
        refreshBtn.nextFocusDownId = refreshBtn.id
        closeBtn.nextFocusLeftId = refreshBtn.id
        closeBtn.nextFocusRightId = closeBtn.id
        closeBtn.nextFocusUpId = closeBtn.id
        closeBtn.nextFocusDownId = closeBtn.id

        val container = ScrollView(activity).apply {
            isFocusable = false
            isFocusableInTouchMode = false
            isFillViewport = true
            addView(root)
        }
        next = AlertDialog.Builder(activity).setView(container).create()
        open(next, anchor) { manager.cancelQr(); accountRefresh = null }
        next.window?.setLayout(
            (activity.resources.displayMetrics.widthPixels * 0.60f).toInt().coerceAtMost(dp(620)),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        closeBtn.requestFocus()
        closeBtn.post { if (dialog === next && next.isShowing && !preferRefreshFocus) closeBtn.requestFocus() }
        start()
    }
    fun confirm(title: String,message: String,anchor: View?,action: ()->Unit) {
        val next=AlertDialog.Builder(activity).setTitle(title).setMessage(message).setNegativeButton("取消",null).setPositiveButton("确认") { _,_-> action() }.create()
        open(next,anchor); next.getButton(AlertDialog.BUTTON_NEGATIVE).requestFocus()
    }
    fun choose(title: String,labels: List<String>,anchor: View?,onChoice: (Int)->Unit,extra: String?=null,onExtra: ()->Unit={}) {
        val builder=AlertDialog.Builder(activity).setTitle(title).setItems(labels.toTypedArray()) { _,index-> onChoice(index) }.setNegativeButton("取消",null)
        if(extra!=null) builder.setNeutralButton(extra) { _,_-> onExtra() }
        val next=builder.create(); open(next,anchor); next.listView.requestFocus()
    }
    fun episodePicker(count: Int,current: Int,anchor: View?,select: (Int)->Unit) {
        val content=column(); var digits=(current+1).toString(); var replace=true
        val value=label(digits,28f).apply { gravity=Gravity.CENTER }; content.addView(value)
        val error=label("定位到该集，再按确认播放",14f); content.addView(error)
        fun digit(key: String) { digits=if(replace) key else (digits+key).take(6); replace=false; value.text=digits; error.text="定位到该集，再按确认播放" }
        fun erase() { digits=if(replace) "" else digits.dropLast(1); replace=false; value.text=digits.ifEmpty { "—" } }
        val buttons=mutableListOf<Button>()
        listOf(listOf("1","2","3"),listOf("4","5","6"),listOf("7","8","9"),listOf("清空","0","退格")).forEach { keys ->
            val row=LinearLayout(activity)
            keys.forEach { key ->
                val button=Button(activity).apply {
                    id=View.generateViewId(); text=key; minHeight=dp(42)
                    backgroundTintList=android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused),intArrayOf()),intArrayOf(TvStyle.accent,TvStyle.surface))
                    setTextColor(TvStyle.accentFocusTextColor())
                    setOnClickListener { when(key) { "清空"->{ digits="";replace=false;value.text="—" }; "退格"->erase(); else->digit(key) } }
                }
                buttons+=button
                row.addView(button,LinearLayout.LayoutParams(0,-2,1f))
            }
            content.addView(row)
        }
        val next=AlertDialog.Builder(activity).setTitle("跳转集数 · 1—$count").setView(ScrollView(activity).apply { addView(content) }).setNegativeButton("取消",null).setPositiveButton("定位",null).create()
        next.setOnKeyListener { _,key,event ->
            when {
                key in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> { if(event.action==KeyEvent.ACTION_DOWN) digit((key-KeyEvent.KEYCODE_0).toString()); true }
                key==KeyEvent.KEYCODE_DEL -> { if(event.action==KeyEvent.ACTION_DOWN) erase(); true }
                else -> false
            }
        }
        open(next,anchor)
        val locate=next.getButton(AlertDialog.BUTTON_POSITIVE)
        val cancel=next.getButton(AlertDialog.BUTTON_NEGATIVE)
        buttons.forEachIndexed { i,button ->
            button.nextFocusLeftId=buttons[if(i%3==0) i else i-1].id
            button.nextFocusRightId=buttons[if(i%3==2) i else i+1].id
            button.nextFocusUpId=buttons[if(i<3) i else i-3].id
            button.nextFocusDownId=if(i<9) buttons[i+3].id else locate.id
        }
        locate.nextFocusUpId=buttons[10].id; cancel.nextFocusUpId=buttons[9].id
        next.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val target=EpisodeTarget.parse(digits,count)
            if(target==null) error.text="请输入 1—$count 之间的集数"
            else { next.dismiss(); select(target) }
        }
        buttons.first().requestFocus()
    }
    private fun qr(url: String)=ImageView(activity).apply {
        val bits=QRCodeWriter().encode(url,BarcodeFormat.QR_CODE,360,360)
        val pixels=IntArray(360*360) { i->if(bits[i%360,i/360]) Color.BLACK else Color.WHITE }
        setImageBitmap(Bitmap.createBitmap(pixels,360,360,Bitmap.Config.ARGB_8888))
        contentDescription="二维码"
    }
    fun phoneInput(anchor: View?,submit: (String)->Unit) {
        val connectivity=activity.getSystemService(ConnectivityManager::class.java)
        val network=connectivity.activeNetwork
        val capabilities=connectivity.getNetworkCapabilities(network)
        val address=connectivity.getLinkProperties(network)?.linkAddresses?.map { it.address }?.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        if(address==null || capabilities==null || !(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) {
            info("手机输入","请让电视和手机连接同一局域网（Wi-Fi 或有线网络）后重试。",anchor); return
        }
        val content=column(); val status=label("正在生成二维码…"); content.addView(status)
        val next=AlertDialog.Builder(activity).setTitle("手机输入剧名").setView(content).setNegativeButton("关闭",null).create()
        open(next,anchor)
        worker.execute {
            try {
                val session=PhoneSearchServer(address,{ query -> main.post { if(dialog===next) { next.dismiss(); submit(query) } } },{ main.post { if(dialog===next) { content.removeAllViews(); content.addView(label("二维码已过期，请关闭后重新打开。")) } } })
                main.post {
                    if(dialog!==next) { session.close(); return@post }
                    phone=session; content.removeAllViews()
                    val row=LinearLayout(activity).apply { gravity=Gravity.CENTER_VERTICAL }
                    row.addView(qr(session.url),LinearLayout.LayoutParams(dp(185),dp(185)))
                    val instructions=column()
                    instructions.addView(label("手机扫码后用浏览器打开，输入剧名发送到电视。\n需连接同一局域网；关闭窗口即失效，最长 5 分钟。",16f))
                    instructions.addView(label(session.url,TvStyle.TEXT_META_SP).apply { setTextColor(TvStyle.muted) })
                    row.addView(instructions,LinearLayout.LayoutParams(0,-2,1f)); content.addView(row)
                }
            } catch(_: Exception) { main.post { if(dialog===next) status.text="无法开启手机输入，请检查网络后重试。" } }
        }
    }
    fun libraryTransfer(backup: String,anchor: View?,restore: (BackupData,Boolean)->Unit) {
        val connectivity=activity.getSystemService(ConnectivityManager::class.java)
        val network=connectivity.activeNetwork; val capabilities=connectivity.getNetworkCapabilities(network)
        val address=connectivity.getLinkProperties(network)?.linkAddresses?.map { it.address }?.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        if(address==null || capabilities==null || !(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) {
            info("备份与恢复","请让电视和手机连接同一局域网后重试。",anchor); return
        }
        val content=column(); val status=label("正在生成二维码…"); content.addView(status)
        val next=AlertDialog.Builder(activity).setTitle("手机备份与恢复").setView(ScrollView(activity).apply { addView(content) }).setNegativeButton("关闭",null).create()
        open(next,anchor)
        worker.execute {
            try {
                val session=LibraryTransferServer(address,backup,{ data -> main.post {
                    if(dialog!==next) return@post
                    next.dismiss()
                    val preview=column()
                    preview.addView(label("备份含 ${data.favorites.size} 部收藏、${data.history.size} 条观看记录、${data.searches.size} 条搜索、${data.later.size} 部稍后看、${data.hidden.size} 部已隐藏推荐。\n\n收藏合并，观看位置以较新的记录为准；已有收藏优先保留（最多 500 部），历史保留最近 200 条。",16f))
                    val settings=CheckBox(activity).apply { text="同时恢复播放设置和内容分类"; isChecked=false }; preview.addView(settings)
                    val confirm=AlertDialog.Builder(activity).setTitle("确认恢复本机记录")
                        .setView(ScrollView(activity).apply { addView(preview) }).setNegativeButton("取消",null)
                        .setPositiveButton("合并恢复") { _,_-> restore(data,settings.isChecked) }.create()
                    open(confirm,anchor); confirm.getButton(AlertDialog.BUTTON_NEGATIVE).requestFocus()
                } },{ main.post { if(dialog===next) { content.removeAllViews(); content.addView(label("二维码已过期，请关闭后重新打开。")) } } })
                main.post {
                    if(dialog!==next) { session.close(); return@post }
                    phone=session; content.removeAllViews()
                    val row=LinearLayout(activity).apply { gravity=Gravity.CENTER_VERTICAL }
                    row.addView(qr(session.url),LinearLayout.LayoutParams(dp(185),dp(185)))
                    val instructions=column()
                    instructions.addView(label("手机扫码，用浏览器下载备份或选择备份文件恢复。\n仅限同一局域网；关闭即失效，最长 5 分钟。恢复需在电视确认。",16f))
                    instructions.addView(label(session.url,TvStyle.TEXT_META_SP).apply { setTextColor(TvStyle.muted) }); row.addView(instructions,LinearLayout.LayoutParams(0,-2,1f)); content.addView(row)
                }
            } catch(_: Exception) { main.post { if(dialog===next) status.text="无法开启备份传输，请检查网络后重试。" } }
        }
    }
}
