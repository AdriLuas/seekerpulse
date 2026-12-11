package com.jeonjoe.seekerpulse

import android.app.Activity
import android.app.AlertDialog
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * SeekerPulse — native Android (Kotlin, plain Views, no AndroidX).
 *
 * Bottom navigation: Pulse (watchlist), New Pools (fresh Solana DEX pools),
 * Alerts (local price-move notifications), Check (paste a mint, plain
 * verdict), Settings (currency, refresh, API key, wallet, privacy, about).
 * Token cards open a detail screen with its own back arrow; the system Back
 * button returns to Pulse first, then exits.
 *
 * Market data: CoinGecko / GeckoTerminal (CoinGecko onchain). Wallet:
 * Mobile Wallet Adapter connect + sign-message (see MwaClient). Read-only —
 * no transactions are ever sent, no private keys are ever requested.
 */
class MainActivity : Activity() {

    private lateinit var content: LinearLayout
    private lateinit var contentScroll: ScrollView
    private lateinit var status: TextView
    private lateinit var headerTitle: TextView
    private lateinit var headerSubtitle: TextView
    private lateinit var backButton: ImageButton
    private lateinit var refreshButton: ImageButton
    private lateinit var bottomNav: LinearLayout
    private val navItems = LinkedHashMap<String, LinearLayout>()

    private var tab = "pulse"
    private var detailMint: String? = null
    private var detailSymbol: String? = null
    private var privacyOpen = false
    private var loadGeneration = 0

    private val prefs by lazy { getSharedPreferences("seekerpulse", Context.MODE_PRIVATE) }
    private val apiKey: String? get() = prefs.getString("cg_api_key", null)?.ifBlank { null }
    private val currency: String get() = prefs.getString("currency", "usd") ?: "usd"

    @Volatile private var walletSession: MwaSession? = null
    @Volatile private var walletBusy = false
    private var walletStatusText = ""

    @Volatile private var poolsLoading = false
    private var poolsRetryCount = 0
    private val poolsRetry = Runnable {
        if (tab == "pools" && detailMint == null) loadPools(silent = true)
    }

    private val handler = Handler(Looper.getMainLooper())
    private val autoRefresh = object : Runnable {
        override fun run() {
            val intervalSec = prefs.getInt("refresh_interval_sec", 60)
            if (intervalSec > 0 && detailMint == null && !privacyOpen) {
                when (tab) {
                    "pulse" -> loadPulse(silent = true)
                    "pools" -> loadPools(silent = true)
                }
            }
            if (intervalSec > 0) handler.postDelayed(this, intervalSec * 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        content = findViewById(R.id.content)
        contentScroll = findViewById(R.id.contentScroll)
        status = findViewById(R.id.statusText)
        headerTitle = findViewById(R.id.headerTitle)
        headerSubtitle = findViewById(R.id.headerSubtitle)
        backButton = findViewById(R.id.backButton)
        refreshButton = findViewById(R.id.refreshButton)
        bottomNav = findViewById(R.id.bottomNav)

        applyEdgeToEdge()
        tintHeaderIcons()
        buildBottomNav()

        backButton.setOnClickListener { onBackPressed() }
        refreshButton.setOnClickListener { refreshCurrent() }

        tab = savedInstanceState?.getString("tab") ?: "pulse"
        detailMint = savedInstanceState?.getString("detail_mint")
        detailSymbol = savedInstanceState?.getString("detail_symbol")
        privacyOpen = savedInstanceState?.getBoolean("privacy_open") ?: false
        walletStatusText = savedInstanceState?.getString("wallet_status") ?: ""

        when {
            detailMint != null -> showDetail(detailMint!!, detailSymbol ?: "Token")
            privacyOpen -> showPrivacy()
            else -> showTab(tab)
        }
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(autoRefresh)
        val intervalSec = prefs.getInt("refresh_interval_sec", 60)
        if (intervalSec > 0) handler.postDelayed(autoRefresh, intervalSec * 1000L)
    }

    override fun onPause() {
        handler.removeCallbacks(autoRefresh)
        handler.removeCallbacks(poolsRetry)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("tab", tab)
        outState.putString("detail_mint", detailMint)
        outState.putString("detail_symbol", detailSymbol)
        outState.putBoolean("privacy_open", privacyOpen)
        outState.putString("wallet_status", walletStatusText)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            detailMint != null -> {
                detailMint = null
                detailSymbol = null
                showTab(tab)
            }
            privacyOpen -> {
                privacyOpen = false
                showTab("settings")
            }
            tab != "pulse" -> showTab("pulse")
            else -> super.onBackPressed()
        }
    }

    // ---------- chrome: edge-to-edge, bottom nav, header ----------

    private fun applyEdgeToEdge() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        }
        val root = findViewById<View>(R.id.root)
        root.setOnApplyWindowInsetsListener { view, insets ->
            val top: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(
                    WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars()
                )
                top = bars.top
                bottom = bars.bottom
            } else {
                @Suppress("DEPRECATION")
                top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottom = insets.systemWindowInsetBottom
            }
            view.setPadding(view.paddingLeft, top, view.paddingRight, 0)
            bottomNav.setPadding(0, dp(4), 0, bottom + dp(4))
            insets
        }
    }

    private fun tintHeaderIcons() {
        val tint = getColor(R.color.text)
        backButton.setColorFilter(tint)
        refreshButton.setColorFilter(tint)
    }

    private data class NavSpec(val id: String, val label: String, val iconRes: Int)

    private fun buildBottomNav() {
        val specs = listOf(
            NavSpec("pulse", "Pulse", R.drawable.ic_nav_pulse),
            NavSpec("pools", "New Pools", R.drawable.ic_nav_pools),
            NavSpec("alerts", "Alerts", R.drawable.ic_nav_alerts),
            NavSpec("check", "Check", R.drawable.ic_nav_check),
            NavSpec("settings", "Settings", R.drawable.ic_nav_settings)
        )
        for (spec in specs) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                minimumHeight = dp(56)
                isClickable = true
                isFocusable = true
                contentDescription = spec.label
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setPadding(dp(4), dp(6), dp(4), dp(6))
                setOnClickListener {
                    detailMint = null
                    detailSymbol = null
                    privacyOpen = false
                    showTab(spec.id)
                }
            }
            val icon = ImageView(this).apply {
                setImageResource(spec.iconRes)
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
                contentDescription = null
            }
            val label = TextView(this).apply {
                text = spec.label
                textSize = 11f
                gravity = Gravity.CENTER
            }
            item.addView(icon)
            item.addView(label)
            bottomNav.addView(item)
            navItems[spec.id] = item
        }
    }

    private fun updateNavSelection() {
        for ((id, item) in navItems) {
            val selected = id == tab && detailMint == null && !privacyOpen
            val color = getColor(if (selected) R.color.accent else R.color.muted)
            (item.getChildAt(0) as ImageView).setColorFilter(color)
            (item.getChildAt(1) as TextView).apply {
                setTextColor(color)
                setTypeface(typeface, if (selected) Typeface.BOLD else Typeface.NORMAL)
            }
            item.background = if (selected) {
                GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(getColor(R.color.nav_selected))
                }
            } else null
            item.isSelected = selected
        }
    }

    private fun setHeader(title: String, subtitle: String, showBack: Boolean) {
        headerTitle.text = title
        headerSubtitle.text = subtitle
        backButton.visibility = if (showBack) View.VISIBLE else View.GONE
        refreshButton.visibility = if (showBack) View.GONE else View.VISIBLE
    }

    private fun showTab(name: String) {
        tab = name
        loadGeneration++
        contentScroll.scrollTo(0, 0)
        when (name) {
            "pulse" -> {
                setHeader("SeekerPulse", "Solana token pulse for your Seeker", false)
                loadPulse()
            }
            "pools" -> {
                setHeader("New Pools", "Fresh Solana DEX pools, newest first", false)
                loadPools()
            }
            "alerts" -> {
                setHeader("Alerts", "Local price-move notifications", false)
                showAlerts()
            }
            "check" -> {
                setHeader("Check a token", "Paste a mint, get a plain verdict", false)
                showCheck()
            }
            "settings" -> {
                setHeader("Settings", "Display, wallet, privacy and about", false)
                showSettings()
            }
        }
        updateNavSelection()
    }

    private fun refreshCurrent() {
        when {
            detailMint != null -> showDetail(detailMint!!, detailSymbol ?: "Token")
            tab == "pulse" -> loadPulse()
            tab == "pools" -> {
                poolsRetryCount = 0
                handler.removeCallbacks(poolsRetry)
                loadPools(force = true)
            }
            else -> showTab(tab)
        }
    }

    // ---------- shared states ----------

    private fun showLoading(message: String) {
        status.text = message
        content.removeAllViews()
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(48), 0, dp(48))
        }
        wrap.addView(ProgressBar(this).apply {
            isIndeterminate = true
            contentDescription = "Loading"
        })
        wrap.addView(text(message, 14f, false, R.color.muted, 0f).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
        })
        content.addView(wrap)
    }

    private fun showError(message: String, retry: () -> Unit) {
        status.text = "Something went wrong"
        content.removeAllViews()
        val card = card()
        card.addView(text("Could not load data", 17f, true, R.color.text, 0f))
        card.addView(text(message, 14f, false, R.color.muted, 0f).apply {
            setPadding(0, dp(6), 0, dp(12))
        })
        card.addView(primaryButton("Retry") { retry() })
        content.addView(card)
    }

    private fun showEmpty(title: String, message: String) {
        content.removeAllViews()
        val card = card()
        card.addView(text(title, 17f, true, R.color.text, 0f))
        card.addView(text(message, 14f, false, R.color.muted, 0f).apply {
            setPadding(0, dp(6), 0, 0)
        })
        content.addView(card)
    }

    private fun updatedNow(): String =
        "Updated " + SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

    // ---------- Pulse ----------

    private fun watchlist(): List<WatchToken> {
        val extra = prefs.getStringSet("extra_mints", emptySet()) ?: emptySet()
        return Api.DEFAULT_WATCHLIST + extra.map { mint ->
            WatchToken(mint.take(4) + "…", "Custom mint", mint, null)
        }
    }

    private fun loadPulse(silent: Boolean = false) {
        val generation = ++loadGeneration
        if (!silent) showLoading("Loading live Solana prices…")
        thread {
            try {
                val pulses = Api.fetchWatchlist(watchlist(), apiKey)
                runOnUiThread {
                    if (generation != loadGeneration || tab != "pulse" || detailMint != null) {
                        return@runOnUiThread
                    }
                    status.text = "Live · ${updatedNow()} · tap a token for details"
                    content.removeAllViews()
                    content.addView(walletCard())
                    if (pulses.isEmpty()) {
                        content.addView(text("No tokens to show yet.", 14f, false, R.color.muted, 0f))
                    }
                    for (p in pulses) content.addView(pulseCard(p))
                    content.addView(addMintCard())
                    content.addView(attributionText())
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (generation != loadGeneration || tab != "pulse") return@runOnUiThread
                    if (!silent) {
                        showError(
                            "Prices could not be loaded (${e.message}). " +
                                "Check your connection and try again."
                        ) { loadPulse() }
                    }
                }
            }
        }
    }

    private fun pulseCard(p: TokenPulse): View {
        val card = card()
        card.contentDescription = "${p.token.symbol}, ${p.token.name}, " +
            "${Fmt.priceIn(p, currency)}, 24 hour change ${Fmt.pct(p.change24hPct)}. " +
            "Tap for details."
        val top = row()
        top.addView(text("${p.token.symbol}  ·  ${p.token.name}", 17f, true, R.color.text, 1f))
        top.addView(text(Fmt.priceIn(p, currency), 17f, true, R.color.text, 0f))
        card.addView(top)

        val changeColor = if ((p.change24hPct ?: 0.0) >= 0) R.color.accent else R.color.down
        val sub = row()
        sub.addView(text("24h ${Fmt.pct(p.change24hPct)}", 14f, false, changeColor, 1f))
        sub.addView(
            text(
                "Vol ${Fmt.compactUsd(p.volume24hUsd)} · Liq ${Fmt.compactUsd(p.liquidityUsd)}",
                13f, false, R.color.muted, 0f
            )
        )
        card.addView(sub)
        card.setOnClickListener { showDetail(p.token.mint, p.token.symbol, p) }
        return card
    }

    private fun addMintCard(): View {
        val card = card()
        card.addView(text("Add a Solana token by mint address", 15f, true, R.color.text, 0f))
        val input = styledInput("Paste mint address")
        card.addView(input)
        card.addView(secondaryButton("Add to watchlist") {
            val mint = input.text.toString().trim()
            if (mint.length in 32..44) {
                val set = HashSet(prefs.getStringSet("extra_mints", emptySet()) ?: emptySet())
                set.add(mint)
                prefs.edit().putStringSet("extra_mints", set).apply()
                loadPulse()
            } else {
                Toast.makeText(this, "That does not look like a mint address.", Toast.LENGTH_SHORT).show()
            }
        })
        return card
    }

    private fun attributionText(): View =
        text("Data provided by CoinGecko", 12f, false, R.color.muted, 0f).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, dp(4))
        }

    // ---------- Token detail ----------

    private fun showDetail(mint: String, symbol: String, known: TokenPulse? = null) {
        detailMint = mint
        detailSymbol = symbol
        privacyOpen = false
        val generation = ++loadGeneration
        setHeader(symbol, "Token details", true)
        updateNavSelection()
        contentScroll.scrollTo(0, 0)
        showLoading("Loading $symbol details…")
        thread {
            try {
                val check = Api.checkToken(mint)
                runOnUiThread {
                    if (generation != loadGeneration || detailMint != mint) return@runOnUiThread
                    status.text = "Live · ${updatedNow()} · CoinGecko onchain data"
                    content.removeAllViews()

                    val card = card()
                    card.addView(text("${check.symbol} · ${check.name}", 20f, true, R.color.text, 0f))
                    val priceLine = if (known != null) {
                        Fmt.priceIn(known, currency) +
                            if (currency == "idr" && known.priceIdr != null) {
                                "  (${Fmt.price(known.priceUsd)})"
                            } else ""
                    } else {
                        Fmt.price(check.priceUsd)
                    }
                    card.addView(text(priceLine, 24f, true, R.color.text, 0f).apply {
                        setPadding(0, dp(8), 0, 0)
                    })
                    if (known?.change24hPct != null) {
                        val changeColor =
                            if (known.change24hPct >= 0) R.color.accent else R.color.down
                        card.addView(
                            text(
                                "24h ${Fmt.pct(known.change24hPct)} · " +
                                    Fmt.plainMove(check.symbol, known.change24hPct),
                                14f, false, changeColor, 0f
                            ).apply { setPadding(0, dp(4), 0, 0) }
                        )
                    }
                    card.addView(detailRow("Liquidity (all DEX pools)", Fmt.compactUsd(check.liquidityUsd)))
                    card.addView(detailRow("Volume 24h", Fmt.compactUsd(check.volume24hUsd)))
                    card.addView(detailRow("Fully diluted value", Fmt.compactUsd(check.fdvUsd)))
                    card.addView(
                        text(check.verdict, 15f, true, R.color.accent, 0f)
                            .apply { setPadding(0, dp(12), 0, 0) }
                    )
                    content.addView(card)

                    val mintCard = card()
                    mintCard.addView(text("Mint address", 15f, true, R.color.text, 0f))
                    mintCard.addView(text(mint, 13f, false, R.color.muted, 0f).apply {
                        setPadding(0, dp(6), 0, dp(10))
                        setTextIsSelectable(true)
                    })
                    mintCard.addView(secondaryButton("Copy mint address") {
                        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("Solana mint", mint))
                        Toast.makeText(this, "Mint address copied.", Toast.LENGTH_SHORT).show()
                    })
                    val extra = prefs.getStringSet("extra_mints", emptySet()) ?: emptySet()
                    if (mint in extra) {
                        mintCard.addView(secondaryButton("Remove from watchlist") {
                            val set = HashSet(extra)
                            set.remove(mint)
                            prefs.edit().putStringSet("extra_mints", set).apply()
                            detailMint = null
                            detailSymbol = null
                            showTab("pulse")
                        })
                    }
                    content.addView(mintCard)
                    content.addView(attributionText())
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (generation != loadGeneration || detailMint != mint) return@runOnUiThread
                    showError("Token details could not be loaded (${e.message}).") {
                        showDetail(mint, symbol, known)
                    }
                }
            }
        }
    }

    private fun detailRow(label: String, value: String): View {
        val r = row()
        r.setPadding(0, dp(8), 0, 0)
        r.addView(text(label, 14f, false, R.color.muted, 1f))
        r.addView(text(value, 14f, true, R.color.text, 0f))
        return r
    }

    // ---------- Wallet (Mobile Wallet Adapter) ----------

    private fun walletCard(): View {
        val card = card()
        val titleRow = row()
        val icon = ImageView(this).apply {
            setImageResource(R.drawable.ic_wallet)
            setColorFilter(getColor(R.color.accent))
            layoutParams = LinearLayout.LayoutParams(dp(24), dp(24)).apply {
                marginEnd = dp(10)
            }
            contentDescription = null
        }
        titleRow.addView(icon)
        titleRow.addView(text("Wallet", 17f, true, R.color.text, 1f))
        card.addView(titleRow)

        val session = walletSession
        val account = session?.authorization?.accounts?.firstOrNull()
        val savedAddress = prefs.getString("wallet_address", null)
        when {
            walletBusy -> {
                card.addView(
                    text(
                        walletStatusText.ifEmpty { "Waiting for wallet…" },
                        14f, false, R.color.muted, 0f
                    ).apply { setPadding(0, dp(8), 0, dp(4)) }
                )
                card.addView(ProgressBar(this).apply { isIndeterminate = true })
            }
            account != null -> {
                card.addView(
                    text(
                        "Connected: ${account.label?.plus(" · ") ?: ""}${account.shortAddress}",
                        15f, true, R.color.accent, 0f
                    ).apply { setPadding(0, dp(8), 0, 0) }
                )
                card.addView(
                    text(account.addressBase58, 12f, false, R.color.muted, 0f)
                        .apply { setPadding(0, dp(2), 0, dp(10)); setTextIsSelectable(true) }
                )
                if (walletStatusText.isNotEmpty()) {
                    card.addView(
                        text(walletStatusText, 13f, false, R.color.muted, 0f)
                            .apply { setPadding(0, 0, 0, dp(10)) }
                    )
                }
                card.addView(primaryButton("Sign message") { signWalletMessage() })
                card.addView(secondaryButton("Disconnect") { disconnectWallet() })
            }
            else -> {
                card.addView(
                    text(
                        "Connect a Solana wallet with Mobile Wallet Adapter " +
                            "(Phantom, Solflare, Seeker wallet). Read-only: " +
                            "SeekerPulse never sends transactions.",
                        14f, false, R.color.muted, 0f
                    ).apply { setPadding(0, dp(8), 0, dp(10)) }
                )
                if (savedAddress != null) {
                    card.addView(
                        text("Last connected: $savedAddress", 13f, false, R.color.muted, 0f)
                            .apply { setPadding(0, 0, 0, dp(10)) }
                    )
                }
                if (walletStatusText.isNotEmpty()) {
                    card.addView(
                        text(walletStatusText, 13f, false, R.color.down, 0f)
                            .apply { setPadding(0, 0, 0, dp(10)) }
                    )
                }
                card.addView(primaryButton("Connect wallet") { connectWallet() })
            }
        }
        return card
    }

    private fun refreshWalletUi() {
        runOnUiThread {
            when {
                detailMint != null || privacyOpen -> Unit
                tab == "pulse" -> loadPulse(silent = true)
                tab == "settings" -> showSettings()
            }
        }
    }

    /**
     * Always show a chooser of installed MWA wallets (even if only one is
     * installed) instead of letting Android silently route to a default
     * wallet. The last choice is remembered and marked.
     */
    private fun connectWallet() {
        if (walletBusy) return
        val wallets = MwaSession.findWalletApps(this)
        if (wallets.isEmpty()) {
            walletStatusText =
                "No Mobile Wallet Adapter wallet found. Install Phantom, " +
                    "Solflare, or use the Seeker wallet, then try again."
            refreshWalletUi()
            return
        }
        val lastPackage = prefs.getString("wallet_package", null)
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Choose a wallet")
            .setView(ScrollView(this).apply { addView(list) })
            .setNegativeButton("Cancel", null)
            .create()
        for (wallet in wallets) {
            val rowView = row().apply {
                setPadding(dp(12), dp(12), dp(12), dp(12))
                minimumHeight = dp(56)
                isClickable = true
                isFocusable = true
                contentDescription = "Connect with ${wallet.label}"
            }
            val iconView = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                    marginEnd = dp(14)
                }
                contentDescription = null
                try {
                    setImageDrawable(packageManager.getApplicationIcon(wallet.packageName))
                } catch (_: Exception) {
                    setImageResource(R.drawable.ic_wallet)
                    setColorFilter(getColor(R.color.accent))
                }
            }
            rowView.addView(iconView)
            val labels = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            labels.addView(text(wallet.label, 16f, true, R.color.text, 0f))
            if (wallet.packageName == lastPackage) {
                labels.addView(
                    text("Last used", 13f, false, R.color.accent, 0f)
                        .apply { setPadding(0, dp(2), 0, 0) }
                )
            }
            rowView.addView(labels)
            rowView.setOnClickListener {
                dialog.dismiss()
                prefs.edit().putString("wallet_package", wallet.packageName).apply()
                startWalletConnect(wallet)
            }
            list.addView(rowView)
        }
        if (wallets.size == 1) {
            list.addView(
                text(
                    "Only one compatible wallet is installed on this phone. " +
                        "Install another (e.g. Solflare) and it will appear here.",
                    13f, false, R.color.muted, 0f
                ).apply { setPadding(dp(12), dp(8), dp(12), dp(4)) }
            )
        }
        dialog.show()
    }

    private fun startWalletConnect(wallet: WalletApp) {
        if (walletBusy) return
        walletBusy = true
        walletStatusText = "Opening ${wallet.label}… approve the connection there."
        refreshWalletUi()
        val savedToken = prefs.getString("wallet_auth_token", null)
        thread {
            try {
                val session = MwaSession.connect(
                    targetPackage = wallet.packageName,
                    launchIntent = { intent ->
                        runOnUiThread {
                            try {
                                @Suppress("DEPRECATION")
                                startActivityForResult(intent, 1001)
                            } catch (e: Exception) {
                                Toast.makeText(
                                    this,
                                    "Could not open a wallet app: ${e.message}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    },
                    authToken = savedToken
                )
                walletSession = session
                val auth = session.authorization
                val account = auth?.accounts?.firstOrNull()
                if (auth != null && account != null) {
                    prefs.edit()
                        .putString("wallet_auth_token", auth.authToken)
                        .putString("wallet_address", account.shortAddress)
                        .apply()
                }
                walletStatusText = "Connected via Mobile Wallet Adapter."
            } catch (e: Exception) {
                walletSession = null
                walletStatusText = e.message ?: "Wallet connection failed."
                // A stale auth token can cause authorize to fail; clear it so
                // the next attempt does a fresh authorization.
                if (savedToken != null) {
                    prefs.edit().remove("wallet_auth_token").apply()
                }
            } finally {
                walletBusy = false
                refreshWalletUi()
            }
        }
    }

    private fun signWalletMessage() {
        val session = walletSession
        if (session == null || !session.isOpen) {
            walletSession = null
            walletStatusText = "Session ended. Connect again to sign."
            refreshWalletUi()
            return
        }
        if (walletBusy) return
        walletBusy = true
        walletStatusText = "Opening wallet… approve the signature there."
        refreshWalletUi()
        thread {
            try {
                val message = "SeekerPulse sign-in"
                val signed = session.signMessage(message)
                val signature = if (signed.size > message.length) {
                    signed.copyOfRange(message.length, signed.size)
                } else signed
                walletStatusText =
                    "Signed ✓ \"$message\" · signature ${Base58.encode(signature).take(16)}…"
            } catch (e: Exception) {
                walletStatusText = e.message ?: "Signing failed."
                if (!session.isOpen) walletSession = null
            } finally {
                walletBusy = false
                refreshWalletUi()
            }
        }
    }

    private fun disconnectWallet() {
        val session = walletSession
        walletSession = null
        walletStatusText = ""
        prefs.edit().remove("wallet_auth_token").remove("wallet_address").apply()
        if (session != null) {
            thread { session.disconnect(deauthorize = true) }
        }
        refreshWalletUi()
    }

    // ---------- New pools ----------

    /**
     * New pools, cache-first: Api serves data younger than 60s without a
     * network call, and keeps serving the last good data if a refresh
     * fails (e.g. GeckoTerminal 429). [force] (manual refresh / Retry)
     * bypasses the freshness window but still falls back to cache.
     * Failures with nothing cached auto-retry with backoff (15s/30s/60s).
     */
    private fun loadPools(silent: Boolean = false, force: Boolean = false) {
        if (poolsLoading) return
        poolsLoading = true
        val generation = ++loadGeneration
        val hasCache = Api.poolsCacheAgeSec() != null
        if (!silent && !hasCache) showLoading("Loading newest Solana DEX pools…")
        thread {
            try {
                val result = Api.fetchNewPools(apiKey, force)
                val pools = result.pools
                runOnUiThread {
                    poolsLoading = false
                    if (generation != loadGeneration || tab != "pools" || detailMint != null) {
                        return@runOnUiThread
                    }
                    if (!result.fromCache) poolsRetryCount = 0
                    status.text = when {
                        result.refreshError != null ->
                            "Showing last data from ${result.cacheAgeSec}s ago — " +
                                "refresh failed, retrying automatically. " +
                                "Most new pools are tiny and risky."
                        result.fromCache ->
                            "Updated ${result.cacheAgeSec}s ago · most new pools " +
                                "are tiny and risky — liquidity is shown so you can judge"
                        else ->
                            "Live · ${updatedNow()} · most new pools are tiny " +
                                "and risky — liquidity is shown so you can judge"
                    }
                    if (result.refreshError != null) schedulePoolsRetry()
                    if (pools.isEmpty()) {
                        showEmpty(
                            "No new pools right now",
                            "The onchain feed returned no pools. Pull refresh in a minute."
                        )
                        return@runOnUiThread
                    }
                    content.removeAllViews()
                    for (pool in pools) {
                        val card = card()
                        card.addView(text(pool.name, 16f, true, R.color.text, 0f))
                        val sub = row()
                        sub.addView(
                            text(
                                "Liquidity ${Fmt.compactUsd(pool.reserveUsd)}",
                                14f, false, R.color.accent, 1f
                            )
                        )
                        sub.addView(
                            text(
                                "Vol 24h ${Fmt.compactUsd(pool.volume24hUsd)}",
                                13f, false, R.color.muted, 0f
                            )
                        )
                        card.addView(sub)
                        card.addView(
                            text(
                                "${pool.dex ?: "DEX"} · created " +
                                    "${pool.createdAt.replace("T", " ").removeSuffix("Z")} UTC",
                                12f, false, R.color.muted, 0f
                            )
                        )
                        content.addView(card)
                    }
                    content.addView(attributionText())
                }
            } catch (e: Exception) {
                // Only reached with nothing cached (Api serves cache on
                // refresh failure). Friendly message + auto-retry.
                runOnUiThread {
                    poolsLoading = false
                    if (generation != loadGeneration || tab != "pools") return@runOnUiThread
                    schedulePoolsRetry()
                    showError(
                        Api.friendlyError(e) + " Retrying automatically…"
                    ) { loadPools(force = true) }
                }
            }
        }
    }

    /** Exponential-backoff auto-retry for New Pools: 15s, 30s, then 60s. */
    private fun schedulePoolsRetry() {
        if (poolsRetryCount >= 3) return
        val delaySec = longArrayOf(15, 30, 60)[poolsRetryCount]
        poolsRetryCount++
        handler.removeCallbacks(poolsRetry)
        handler.postDelayed(poolsRetry, delaySec * 1000L)
    }

    // ---------- Alerts ----------

    private fun showAlerts() {
        loadGeneration++
        status.text = "Checked on this phone every ~15 minutes. No account, no server."
        content.removeAllViews()

        val card = card()
        card.addView(text("SOL move alert", 17f, true, R.color.text, 0f))
        card.addView(
            text(
                "Notify me when SOL moves at least this much in 24h:",
                14f, false, R.color.muted, 0f
            ).apply { setPadding(0, dp(6), 0, 0) }
        )
        val input = styledInput("e.g. 5").apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(prefs.getFloat("alert_pct", 5f).toString())
        }
        card.addView(input)
        val enabled = prefs.getBoolean("alert_enabled", false)
        card.addView(primaryButton(if (enabled) "Alerts ON — tap to turn off" else "Turn alerts on") {
            val pct = input.text.toString().toFloatOrNull()
            if (pct == null || pct <= 0f) {
                Toast.makeText(this, "Enter a percentage like 5.", Toast.LENGTH_SHORT).show()
                return@primaryButton
            }
            val nowOn = !prefs.getBoolean("alert_enabled", false)
            if (nowOn && !hasNotificationPermission()) {
                requestNotificationPermission {
                    prefs.edit().putFloat("alert_pct", pct).putBoolean("alert_enabled", true).apply()
                    scheduleAlerts()
                    showAlerts()
                }
                return@primaryButton
            }
            prefs.edit().putFloat("alert_pct", pct).putBoolean("alert_enabled", nowOn).apply()
            if (nowOn) scheduleAlerts() else cancelAlerts()
            Toast.makeText(
                this,
                if (nowOn) "Alert set: SOL moves ≥ $pct% in 24h." else "Alerts off.",
                Toast.LENGTH_SHORT
            ).show()
            showAlerts()
        })
        content.addView(card)

        if (!hasNotificationPermission()) {
            val permCard = card()
            permCard.addView(text("Notifications are off", 15f, true, R.color.text, 0f))
            permCard.addView(
                text(
                    "SeekerPulse needs notification permission to tell you when " +
                        "SOL makes a big move. Nothing else is sent to you.",
                    14f, false, R.color.muted, 0f
                ).apply { setPadding(0, dp(6), 0, dp(10)) }
            )
            permCard.addView(secondaryButton("Allow notifications") {
                requestNotificationPermission { showAlerts() }
            })
            content.addView(permCard)
        }

        content.addView(
            text(
                "Tip: add the SeekerPulse home-screen widget for SOL at a glance.",
                13f, false, R.color.muted, 0f
            ).apply { setPadding(0, dp(12), 0, 0) }
        )
    }

    private fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private var pendingPermissionAction: (() -> Unit)? = null

    private fun requestNotificationPermission(after: () -> Unit) {
        if (hasNotificationPermission()) {
            after()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Allow notifications?")
            .setMessage(
                "SeekerPulse only notifies you about big SOL price moves " +
                    "you set an alert for. No ads, no other messages."
            )
            .setPositiveButton("Continue") { _, _ ->
                pendingPermissionAction = after
                if (Build.VERSION.SDK_INT >= 33) {
                    requestPermissions(
                        arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7
                    )
                }
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7) {
            val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            Toast.makeText(
                this,
                if (granted) "Notifications allowed." else "Notifications stay off.",
                Toast.LENGTH_SHORT
            ).show()
            pendingPermissionAction?.invoke()
            pendingPermissionAction = null
        }
    }

    private fun alertIntent(): PendingIntent {
        val intent = Intent(this, AlertReceiver::class.java)
        return PendingIntent.getBroadcast(
            this, 42, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun scheduleAlerts() {
        val alarm = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        alarm.setInexactRepeating(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + 60_000,
            15 * 60_000L,
            alertIntent()
        )
    }

    private fun cancelAlerts() {
        val alarm = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        alarm.cancel(alertIntent())
    }

    // ---------- Check ----------

    private fun showCheck() {
        loadGeneration++
        status.text = "Paste any Solana mint. You get price, liquidity and a plain verdict."
        content.removeAllViews()
        val card = card()
        card.addView(text("Token mint address", 15f, true, R.color.text, 0f))
        val input = styledInput("Solana mint address")
        card.addView(input)
        val result = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(primaryButton("Check token") {
            val mint = input.text.toString().trim()
            if (mint.length !in 32..44) {
                Toast.makeText(this, "Paste a full mint address first.", Toast.LENGTH_SHORT).show()
                return@primaryButton
            }
            status.text = "Checking onchain data…"
            result.removeAllViews()
            result.addView(ProgressBar(this).apply { isIndeterminate = true })
            thread {
                try {
                    val check = Api.checkToken(mint)
                    runOnUiThread {
                        status.text = "Checked just now · CoinGecko onchain data"
                        result.removeAllViews()
                        val rCard = card()
                        rCard.addView(
                            text("${check.symbol} · ${check.name}", 18f, true, R.color.text, 0f)
                        )
                        rCard.addView(
                            text("Price ${Fmt.price(check.priceUsd)}", 16f, true, R.color.text, 0f)
                                .apply { setPadding(0, dp(6), 0, 0) }
                        )
                        rCard.addView(detailRow("Liquidity", Fmt.compactUsd(check.liquidityUsd)))
                        rCard.addView(detailRow("Volume 24h", Fmt.compactUsd(check.volume24hUsd)))
                        rCard.addView(detailRow("Fully diluted value", Fmt.compactUsd(check.fdvUsd)))
                        rCard.addView(
                            text(check.verdict, 15f, true, R.color.accent, 0f)
                                .apply { setPadding(0, dp(12), 0, dp(10)) }
                        )
                        rCard.addView(secondaryButton("Open full details") {
                            showDetail(mint, check.symbol)
                        })
                        result.addView(rCard)
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        status.text = "Check failed"
                        result.removeAllViews()
                        result.addView(
                            text(
                                "Could not check that mint (${e.message}). " +
                                    "Make sure it is a Solana token mint.",
                                14f, false, R.color.down, 0f
                            )
                        )
                    }
                }
            }
        })
        content.addView(card)
        content.addView(result)
    }

    // ---------- Settings ----------

    private fun showSettings() {
        loadGeneration++
        status.text = "Changes apply immediately and stay on this phone."
        content.removeAllViews()

        // Display currency
        val currencyCard = card()
        currencyCard.addView(text("Display currency", 16f, true, R.color.text, 0f))
        currencyCard.addView(
            text(
                "Prices from CoinGecko, shown in US dollars or Indonesian rupiah.",
                13f, false, R.color.muted, 0f
            ).apply { setPadding(0, dp(4), 0, dp(10)) }
        )
        currencyCard.addView(
            segmented(
                listOf("usd" to "USD ($)", "idr" to "IDR (Rp)"),
                currency
            ) { chosen ->
                prefs.edit().putString("currency", chosen).apply()
                showSettings()
            }
        )
        content.addView(currencyCard)

        // Refresh interval
        val refreshCard = card()
        refreshCard.addView(text("Auto-refresh", 16f, true, R.color.text, 0f))
        refreshCard.addView(
            text(
                "How often Pulse and New Pools reload while the app is open.",
                13f, false, R.color.muted, 0f
            ).apply { setPadding(0, dp(4), 0, dp(10)) }
        )
        val interval = prefs.getInt("refresh_interval_sec", 60)
        refreshCard.addView(
            segmented(
                listOf("0" to "Manual", "30" to "30s", "60" to "1m", "300" to "5m"),
                interval.toString()
            ) { chosen ->
                prefs.edit().putInt("refresh_interval_sec", chosen.toInt()).apply()
                onResume()
                showSettings()
            }
        )
        content.addView(refreshCard)

        // Alert threshold default
        val alertCard = card()
        alertCard.addView(text("Default alert threshold", 16f, true, R.color.text, 0f))
        alertCard.addView(
            text(
                "SOL 24h move percentage that triggers an alert.",
                13f, false, R.color.muted, 0f
            ).apply { setPadding(0, dp(4), 0, 0) }
        )
        val alertInput = styledInput("e.g. 5").apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(prefs.getFloat("alert_pct", 5f).toString())
        }
        alertCard.addView(alertInput)
        alertCard.addView(secondaryButton("Save threshold") {
            val pct = alertInput.text.toString().toFloatOrNull()
            if (pct == null || pct <= 0f) {
                Toast.makeText(this, "Enter a percentage like 5.", Toast.LENGTH_SHORT).show()
            } else {
                prefs.edit().putFloat("alert_pct", pct).apply()
                Toast.makeText(this, "Alert threshold saved: $pct%.", Toast.LENGTH_SHORT).show()
            }
        })
        content.addView(alertCard)

        // Wallet
        content.addView(walletCard())

        // CoinGecko API key
        val keyCard = card()
        keyCard.addView(text("CoinGecko API key (optional)", 16f, true, R.color.text, 0f))
        keyCard.addView(
            text(
                "Your own key raises rate limits. It is stored only on this " +
                    "phone and sent only to CoinGecko.",
                13f, false, R.color.muted, 0f
            ).apply { setPadding(0, dp(4), 0, 0) }
        )
        val keyInput = styledInput("CoinGecko API key").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.getString("cg_api_key", ""))
        }
        keyCard.addView(keyInput)
        keyCard.addView(secondaryButton("Save key") {
            prefs.edit().putString("cg_api_key", keyInput.text.toString().trim()).apply()
            Toast.makeText(this, "Saved on this device only.", Toast.LENGTH_SHORT).show()
        })
        content.addView(keyCard)

        // Notifications
        val notifCard = card()
        notifCard.addView(text("Notifications", 16f, true, R.color.text, 0f))
        notifCard.addView(
            text(
                if (hasNotificationPermission()) {
                    "Allowed — price-move alerts can notify you."
                } else {
                    "Off — alerts cannot notify you until you allow them."
                },
                13f, false, R.color.muted, 0f
            ).apply { setPadding(0, dp(4), 0, dp(10)) }
        )
        if (!hasNotificationPermission()) {
            notifCard.addView(secondaryButton("Allow notifications") {
                requestNotificationPermission { showSettings() }
            })
        }
        content.addView(notifCard)

        // Privacy + About
        val aboutCard = card()
        aboutCard.addView(text("Privacy", 16f, true, R.color.text, 0f))
        aboutCard.addView(
            text(
                "Read-only app. No account, no tracking, no data collected.",
                13f, false, R.color.muted, 0f
            ).apply { setPadding(0, dp(4), 0, dp(10)) }
        )
        aboutCard.addView(secondaryButton("Privacy policy") { showPrivacy() })
        aboutCard.addView(text("About", 16f, true, R.color.text, 0f).apply {
            setPadding(0, dp(16), 0, 0)
        })
        aboutCard.addView(
            text(
                "SeekerPulse 1.3 — live Solana token pulse, new-pool radar, " +
                    "price-move alerts and Mobile Wallet Adapter connect for " +
                    "Solana Seeker and Android.\n\nData provided by CoinGecko.",
                13f, false, R.color.muted, 0f
            ).apply { setPadding(0, dp(4), 0, 0) }
        )
        content.addView(aboutCard)
        content.addView(attributionText())
    }

    private fun showPrivacy() {
        privacyOpen = true
        loadGeneration++
        setHeader("Privacy policy", "SeekerPulse", true)
        updateNavSelection()
        status.text = "Last updated 12 December 2026"
        contentScroll.scrollTo(0, 0)
        content.removeAllViews()
        val card = card()
        val body = """
            SeekerPulse is a read-only market viewer. It does not collect,
            store on any server, or share your personal data.

            What the app does
            • Shows live Solana token prices, liquidity and new DEX pools
              from the CoinGecko and GeckoTerminal public APIs.
            • Optionally connects to a Solana wallet app on your phone via
              Mobile Wallet Adapter, to display your public address and,
              only when you tap "Sign message", ask the wallet to sign a
              plain-text message. SeekerPulse never requests private keys
              or seed phrases and never sends transactions.
            • Optionally sends local notifications for price moves you
              configure. Alert checks run on your phone.

            Data stored on your device only
            • Your watchlist additions, settings, alert threshold, the
              public wallet address you connected, the wallet authorization
              token, and — if you enter one — your CoinGecko API key.
            • This data stays in the app's private storage, is never
              uploaded, and is deleted when you uninstall the app or
              disconnect the wallet.

            Network requests
            • api.coingecko.com and api.geckoterminal.com for market data.
              If you saved a CoinGecko API key, it is sent only to
              CoinGecko as an API header.
            • A local connection to your wallet app on the same phone for
              Mobile Wallet Adapter. No other servers are contacted.
            • No analytics, no advertising, no tracking SDKs.

            Permissions
            • Internet: to load market data.
            • Notifications (optional): only for price-move alerts you set.

            Contact: via the GitHub repository linked in the store listing.
        """.trimIndent()
        card.addView(text(body, 14f, false, R.color.text, 0f))
        content.addView(card)
    }

    /** Two-or-more option segmented control with ≥48dp touch targets. */
    private fun segmented(
        options: List<Pair<String, String>>,
        selected: String,
        onChosen: (String) -> Unit
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(getColor(R.color.bg))
                setStroke(dp(1), getColor(R.color.card_stroke))
            }
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        for ((value, label) in options) {
            val chosen = value == selected
            val item = TextView(this).apply {
                text = label
                textSize = 14f
                gravity = Gravity.CENTER
                minimumHeight = dp(48)
                isClickable = true
                isFocusable = true
                isSelected = chosen
                contentDescription = label + if (chosen) ", selected" else ""
                setTextColor(getColor(if (chosen) R.color.on_accent else R.color.text))
                setTypeface(typeface, if (chosen) Typeface.BOLD else Typeface.NORMAL)
                if (chosen) {
                    background = GradientDrawable().apply {
                        cornerRadius = dp(9).toFloat()
                        setColor(getColor(R.color.accent))
                    }
                }
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
                setOnClickListener { if (!chosen) onChosen(value) }
            }
            row.addView(item)
        }
        return row
    }

    // ---------- Small view helpers ----------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(getColor(R.color.card))
            setStroke(dp(1), getColor(R.color.card_stroke))
        }
        setPadding(dp(16), dp(14), dp(16), dp(14))
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.setMargins(0, dp(6), 0, dp(6))
        layoutParams = lp
        isClickable = true
        isFocusable = true
    }

    private fun row(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun text(
        s: String,
        sizeSp: Float,
        bold: Boolean,
        colorRes: Int,
        weight: Float
    ): TextView = TextView(this).apply {
        text = s
        textSize = sizeSp
        setTextColor(getColor(colorRes))
        if (bold) setTypeface(typeface, Typeface.BOLD)
        if (weight > 0f) {
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, weight
            )
        }
    }

    private fun styledInput(hintText: String): EditText = EditText(this).apply {
        hint = hintText
        setTextColor(getColor(R.color.text))
        setHintTextColor(getColor(R.color.muted))
        textSize = 15f
        minimumHeight = dp(52)
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(getColor(R.color.bg))
            setStroke(dp(1), getColor(R.color.card_stroke))
        }
        setPadding(dp(14), dp(10), dp(14), dp(10))
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.setMargins(0, dp(10), 0, dp(10))
        layoutParams = lp
        inputType = InputType.TYPE_CLASS_TEXT
    }

    private fun primaryButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            minimumHeight = dp(52)
            setTextColor(getColor(R.color.on_accent))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(getColor(R.color.accent))
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, dp(6), 0, dp(6))
            layoutParams = lp
            setOnClickListener { onClick() }
        }

    private fun secondaryButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            minimumHeight = dp(52)
            setTextColor(getColor(R.color.text))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(getColor(R.color.bg))
                setStroke(dp(1), getColor(R.color.card_stroke))
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, dp(6), 0, dp(6))
            layoutParams = lp
            setOnClickListener { onClick() }
        }
}
