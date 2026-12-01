@file:OptIn(UnstableApi::class)

package pt.nuno.sintonia

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.Toast
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import kotlin.math.abs

class PlayerActivity : AppCompatActivity() {

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var info: View
    private lateinit var infoName: TextView
    private lateinit var infoMeta: TextView
    private lateinit var radioLogo: ImageView
    private lateinit var message: TextView
    private lateinit var zap: View
    private lateinit var epgBox: View
    private lateinit var epgNow: TextView
    private lateinit var epgRange: TextView
    private lateinit var epgProgress: ProgressBar
    private lateinit var epgDesc: TextView
    private lateinit var epgNext: TextView
    private val timeFmt by lazy { DateFormat.getTimeInstance(DateFormat.SHORT) }
    // Lista de canais sobre o vídeo
    private lateinit var root: FrameLayout
    private lateinit var overlay: View
    private lateinit var videoSlot: View
    private lateinit var ovGroupsRv: RecyclerView
    private lateinit var ovChannelsRv: RecyclerView
    private lateinit var ovGroupAdapter: GroupAdapter
    private lateinit var ovChannelAdapter: ChannelAdapter
    private lateinit var ovGuide: GuidePanel
    private var ovGroups: List<String> = emptyList()
    private val overlayOpen get() = overlay.visibility == View.VISIBLE

    /** Tecla cujo "premir" consumimos — o "largar" correspondente também não chega ao leitor. */
    private var swallowedKey = -1

    private val handler = Handler(Looper.getMainLooper())
    private val hideInfo = Runnable { info.visibility = View.GONE }

    /** Zapping: o canal só arranca quando se pára de carregar (toques rápidos saltam sem carregar cada um). */
    private val startPending = Runnable { playCurrent(fromZap = true) }
    /** Telemóvel com os controlos abertos: o guia volta a aparecer quando se pára de mudar de canal. */
    private val epgAfterZap = Runnable {
        if (playerView.isControllerFullyVisible && guideOpen) current?.let { showInfo(it, autoHide = false, withEpg = true) }
    }

    private lateinit var backMenu: View
    /** Setas ▲▼ e botão ◀ (voltar ao menu) aparecem e desaparecem juntos. */
    private var arrowsVisibility: Int
        get() = zap.visibility
        set(v) { zap.visibility = v; backMenu.visibility = v }

    /** Telemóvel, depois de mudar de canal: só as setas ▲▼ (sem os controlos), até [hideArrows]. */
    private var arrowsOnly = false
    private val hideArrows = Runnable {
        arrowsOnly = false
        if (!playerView.isControllerFullyVisible) arrowsVisibility = View.GONE
    }

    /** Telemóvel: só as setas ▲▼ e o nome do canal, sem controlos nem ecrã escurecido, durante [ARROWS_MS]. */
    private fun showArrowsOnly() {
        if (isTv || isInPip()) return
        arrowsOnly = true
        playerView.hideController()
        arrowsVisibility = View.VISIBLE
        current?.let { showInfo(it) }
        handler.removeCallbacks(hideArrows)
        handler.postDelayed(hideArrows, ARROWS_MS)
    }

    private fun isOver(v: View, e: MotionEvent): Boolean {
        if (v.visibility != View.VISIBLE) return false
        val r = android.graphics.Rect()
        v.getGlobalVisibleRect(r)
        return r.contains(e.rawX.toInt(), e.rawY.toInt())
    }

    /** Telemóvel: o guia só aparece quando se pede (botão "Guia" ou deslizar para a esquerda). */
    private var guideOpen = false

    private fun toggleGuide() {
        val ch = current ?: return
        guideOpen = !guideOpen
        if (guideOpen && !playerView.isControllerFullyVisible) playerView.showController() // o listener mostra o guia
        else { playerView.showController(); showInfo(ch, autoHide = false, withEpg = guideOpen) }
    }
    private var retry: Runnable? = null
    private var retries = 0
    private var isTv = false
    private lateinit var prefs: Prefs

    private val current: Channel? get() = Session.list.getOrNull(Session.index)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Session.list.isEmpty()) { finish(); return }
        setContentView(R.layout.activity_player)
        prefs = Prefs(this)
        isTv = Device.isTv(this)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        playerView = findViewById(R.id.player)
        info = findViewById(R.id.info)
        infoName = findViewById(R.id.infoName)
        infoMeta = findViewById(R.id.infoMeta)
        radioLogo = findViewById(R.id.radioLogo)
        message = findViewById(R.id.message)
        zap = findViewById(R.id.zap)
        epgBox = findViewById(R.id.epgBox)
        epgNow = findViewById(R.id.epgNow)
        epgRange = findViewById(R.id.epgRange)
        epgProgress = findViewById(R.id.epgProgress)
        epgDesc = findViewById(R.id.epgDesc)
        epgNext = findViewById(R.id.epgNext)
        setupOverlay()

        backMenu = findViewById(R.id.backMenu)
        backMenu.setOnClickListener { finish() } // volta ao menu principal (no grupo/canal onde estava)
        findViewById<ImageButton>(R.id.zapUp).setOnClickListener { zap(+1) }
        findViewById<ImageButton>(R.id.zapDown).setOnClickListener { zap(-1) }
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { vis ->
            if (!isTv) arrowsVisibility = if (vis == View.VISIBLE || arrowsOnly) View.VISIBLE else View.GONE
            if (vis == View.VISIBLE) { arrowsOnly = false; handler.removeCallbacks(hideArrows) }
            // TV: o guia aparece com os controlos (OK). Telemóvel: só o nome — o guia é pelo botão "Guia"
            // ou deslizando para a esquerda. Ao fechar os controlos desaparece logo.
            if (vis == View.VISIBLE) current?.let { showInfo(it, autoHide = false, withEpg = isTv || guideOpen) }
            else { guideOpen = false; handler.removeCallbacks(hideInfo); info.visibility = View.GONE }
        })

        // Guia chegou/atualizou, e a cada 30 s (barra de progresso / programa seguinte)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { EpgRepo.version.collect { refreshGuides() } }
                launch { while (true) { delay(30_000); refreshGuides() } }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    // Lista aberta: nos grupos (ou no telemóvel) sai; nos canais/janela volta a ecrã inteiro
                    overlayOpen ->
                        if (ovGroupsRv.hasFocus() || root.isInTouchMode) finish() else closeChannels()
                    playerView.isControllerFullyVisible -> playerView.hideController()
                    // Ecrã inteiro: abre a lista com o canal na janela
                    else -> if (!openChannels()) finish()
                }
            }
        })
    }

    override fun onStart() {
        super.onStart()
        if (Session.list.isEmpty()) return
        checkUpdateQuietly()
        // Arranque rápido: começa a tocar com 1 s de vídeo em vez dos 2,5 s de origem
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 40_000, 1_000, 3_000)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        ChannelCheck.stop() // a verificação de canais não compete com o vídeo pela rede
        // Se o primeiro descodificador falhar (acontece com DRM em tablets antigos), tenta o seguinte
        val renderers = DefaultRenderersFactory(this).setEnableDecoderFallback(true)
        player = ExoPlayer.Builder(this, renderers).setLoadControl(loadControl).build().also {
            it.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                /* handleAudioFocus = */ true
            )
            it.setHandleAudioBecomingNoisy(true)
            it.addListener(listener)
            it.playWhenReady = true
            playerView.player = it
        }
        playCurrent()
    }

    /** Outro canal escolhido com o leitor já aberto (ex.: em Picture-in-Picture). */
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        if (player != null) playCurrent()
    }

    override fun onResume() {
        super.onResume()
        if (pipSupported() && !pipReceiverOn) {
            ContextCompat.registerReceiver(this, pipReceiver, IntentFilter(PIP_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
            pipReceiverOn = true
        }
        updatePipParams()
    }

    override fun onDestroy() {
        if (pipReceiverOn) { runCatching { unregisterReceiver(pipReceiver) }; pipReceiverOn = false }
        super.onDestroy()
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(startPending)
        handler.removeCallbacks(epgAfterZap)
        handler.removeCallbacks(hideArrows)
        cancelRetry()
        playerView.player = null
        player?.release()
        player = null
    }

    // ---------- Reprodução ----------

    /** Momento em que se pediu o canal (para medir o tempo até à imagem). */
    private var zapStartedAt = 0L
    private var zapMeasured = true

    private fun playCurrent(fromZap: Boolean = false) {
        handler.removeCallbacks(startPending)
        val ch = current ?: return
        zapStartedAt = android.os.SystemClock.elapsedRealtime()
        zapMeasured = false
        retries = 0
        cancelRetry()
        message.visibility = View.GONE
        message.text = ""
        prefs.lastKey = ch.key
        // no zapping a interface já foi tratada em zap() (no telemóvel os botões ▲▼ ficam)
        if (!fromZap) {
            playerView.hideController()
            showInfo(ch)
        }
        if (ch.isRadio) {
            radioLogo.visibility = if (overlayOpen) View.GONE else View.VISIBLE
            radioLogo.load(ch.logo) { error(R.drawable.ic_radio); fallback(R.drawable.ic_radio) }
        } else {
            radioLogo.visibility = View.GONE
        }
        start(ch)
        updatePipParams()
    }

    private fun start(ch: Channel) {
        val p = player ?: return
        try {
            p.setMediaSource(StreamFactory.build(this, ch))
            p.prepare()
            p.play()
        } catch (e: Exception) {
            showMessage(getString(R.string.cannot_open, e.message ?: e.javaClass.simpleName))
        }
    }

    private fun recordZap() {
        if (zapMeasured) return
        zapMeasured = true
        val ms = android.os.SystemClock.elapsedRealtime() - zapStartedAt
        if (ms in 1..60_000) prefs.recordZap(ms)
    }

    /** Pré-aquece os canais acima e abaixo (DNS + ligação + índice do stream). */
    private fun warmNeighbours() {
        val list = Session.list
        if (list.size < 2) return
        val n = list.size
        ChannelCheck.warm(listOf(list[(Session.index + 1) % n], list[(Session.index - 1 + n) % n]))
    }

    private fun zap(delta: Int) {
        val n = Session.list.size
        if (n == 0) return
        var i = Session.index
        // salta os canais que a verificação marcou como em baixo (no máximo uma volta)
        for (step in 1..n) {
            i = ((i + delta) % n + n) % n
            if (!ChannelCheck.isDead(Session.list[i]) || step == n) break
        }
        Session.index = i
        val ch = Session.list[i]
        // Ao mudar de canal: sem controlos (nada de ecrã escurecido nem botões no meio), só o nome do canal.
        // No telemóvel as setas ▲▼ ficam sozinhas no ecrã e desaparecem uns segundos depois do último toque.
        handler.removeCallbacks(epgAfterZap)
        if (!isTv && !isInPip()) showArrowsOnly()
        else { playerView.hideController(); showInfo(ch) }
        handler.removeCallbacks(startPending)
        handler.postDelayed(startPending, ZAP_DEBOUNCE_MS)
    }

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) = updatePipParams()

        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_READY) {
                retries = 0
                message.visibility = View.GONE
                current?.let { ch ->
                    ChannelCheck.markOk(this@PlayerActivity, ch)
                    if (ch.isRadio) recordZap() // rádio não tem imagem
                    warmNeighbours()
                }
            }
        }

        override fun onRenderedFirstFrame() = recordZap()

        override fun onPlayerError(error: PlaybackException) {
            val p = player ?: return
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                p.seekToDefaultPosition(); p.prepare(); return
            }
            val ch = current ?: return
            if (retries < MAX_RETRIES) {
                retries++
                showMessage(getString(R.string.reconnecting, retries, MAX_RETRIES))
                val r = Runnable { start(ch) }
                retry = r
                handler.postDelayed(r, 2000L * retries)
            } else {
                android.util.Log.w("Sintonia", "falha em ${ch.name}", error)
                val why = error.errorCodeName + decoderDetail(error)
                showMessage(getString(R.string.cannot_open, why))
                ChannelCheck.markFailed(this@PlayerActivity, ch, error.errorCodeName)
            }
        }
    }

    /** Para erros de descodificador: qual falhou e porquê (ajuda a diagnosticar aparelhos antigos). */
    private fun decoderDetail(error: PlaybackException): String {
        val e = generateSequence(error.cause) { it.cause }
            .filterIsInstance<androidx.media3.exoplayer.mediacodec.MediaCodecRenderer.DecoderInitializationException>()
            .firstOrNull() ?: return ""
        val parts = listOfNotNull(e.mimeType, e.codecInfo?.name, "seguro".takeIf { e.secureDecoderRequired }, e.diagnosticInfo ?: e.cause?.message)
        return if (parts.isEmpty()) "" else "\n" + parts.joinToString(" · ").take(160)
    }

    private fun cancelRetry() {
        retry?.let { handler.removeCallbacks(it) }
        retry = null
    }

    // ---------- Interface ----------

    private fun refreshGuides() {
        if (info.visibility == View.VISIBLE && epgBox.tag == true) current?.let(::bindEpg)
        if (overlayOpen) {
            ovGuide.refresh()
            if (ovChannelAdapter.itemCount > 0) {
                ovChannelAdapter.notifyItemRangeChanged(0, ovChannelAdapter.itemCount, ChannelAdapter.PAYLOAD_EPG)
            }
        }
    }

    /**
     * Atualizações também quando a app abre direto num canal: descarrega em segundo plano e avisa
     * sem interromper ("Voltar para o menu para instalar"); o pedido de instalação aparece no menu.
     */
    private fun checkUpdateQuietly() {
        val ready = Updater.pending
        if (ready != null) { notifyUpdate(ready); return }
        if (!Updater.shouldCheck(this)) return
        lifecycleScope.launch {
            val r = Updater.check(this@PlayerActivity)
            if (r is Updater.Result.Available) notifyUpdate(r.ready)
        }
    }

    private var updateNotified = 0

    private fun notifyUpdate(ready: Updater.Ready) {
        if (updateNotified == ready.info.versionCode || isFinishing) return
        updateNotified = ready.info.versionCode
        Toast.makeText(this, getString(R.string.update_in_player, ready.info.versionName), Toast.LENGTH_LONG).show()
    }

    // ---------- Lista de canais sobre o vídeo ----------

    private fun setupOverlay() {
        root = findViewById(R.id.root)
        overlay = findViewById(R.id.channelsOverlay)
        videoSlot = findViewById(R.id.videoSlot)
        ovGroupsRv = findViewById(R.id.ovGroups)
        ovChannelsRv = findViewById(R.id.ovChannels)
        ovGuide = GuidePanel(overlay.findViewById(R.id.guidePanel))

        ovGroupAdapter = GroupAdapter(vertical = true) { showOverlayGroup(it, null) }
        ovGroupsRv.layoutManager = LinearLayoutManager(this)
        ovGroupsRv.adapter = ovGroupAdapter

        ovChannelAdapter = ChannelAdapter(
            onClick = { choose(it) },
            onLongClick = { pos ->
                ovChannelAdapter.items.getOrNull(pos)?.let { ch ->
                    val added = Catalog.toggleFavourite(this, ch)
                    ovChannelAdapter.favourites = prefs.favourites
                    ovChannelAdapter.notifyItemChanged(pos)
                    Toast.makeText(this, getString(if (added) R.string.fav_added else R.string.fav_removed, ch.name),
                        Toast.LENGTH_SHORT).show()
                }
            },
            onLeft = { focusOverlayGroup() },
            onFocus = { pos ->
                ovGuide.bind(ovChannelAdapter.items.getOrNull(pos))
                if (prefs.autoPreview) schedulePreview(pos)
            },
            onRight = { videoSlot.requestFocus() },
        )
        ovChannelsRv.layoutManager = LinearLayoutManager(this)
        ovChannelsRv.adapter = ovChannelAdapter
        ovChannelsRv.setHasFixedSize(true)
        ovChannelsRv.itemAnimator = null

        // Janela do vídeo: OK/toque → ecrã inteiro; ◀ volta ao canal focado na lista
        videoSlot.setOnClickListener { closeChannels() }
        videoSlot.setOnKeyListener { _, keyCode, e ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT && e.action == KeyEvent.ACTION_DOWN) {
                focusOverlayChannel(); true
            } else false
        }

        // Botão "Canais" no menu do OK (layout do controlador personalizado)
        playerView.findViewById<View>(R.id.btnChannels)?.setOnClickListener { openChannels() }
        // Botão "Guia" — telemóvel/tablet (na TV o guia vem com o OK)
        playerView.findViewById<View>(R.id.btnGuide)?.apply {
            visibility = if (isTv) View.GONE else View.VISIBLE
            setOnClickListener { toggleGuide() }
        }
        // Botão "Janela flutuante" (PiP) — telemóvel/tablet com suporte
        playerView.findViewById<View>(R.id.btnPip)?.apply {
            visibility = if (pipSupported()) View.VISIBLE else View.GONE
            setOnClickListener { enterPip() }
        }
    }

    /** Abre a lista sobre o vídeo; devolve false se não for possível. */
    private fun openChannels(): Boolean {
        if (overlayOpen) return true
        if (isInPip() || PlaylistRepo.channels.isEmpty()) return false
        val cur = current
        playerView.hideController()
        playerView.useController = false
        handler.removeCallbacks(hideInfo)
        info.visibility = View.GONE
        arrowsVisibility = View.GONE
        radioLogo.visibility = View.GONE
        root.setBackgroundColor(ContextCompat.getColor(this, R.color.bg))

        ovGroups = Catalog.groups(this)
        ovChannelAdapter.favourites = prefs.favourites
        val wanted = prefs.lastGroup?.takeIf { g -> Catalog.channelsFor(this, g).any { it.key == cur?.key } }
        val gi = ovGroups.indexOf(wanted ?: cur?.group).takeIf { it >= 0 } ?: 0
        ovGroupAdapter.submit(ovGroups, gi)
        overlay.visibility = View.VISIBLE
        showOverlayGroup(gi, cur?.key)
        ovGuide.bind(cur)
        placeVideoInSlot()
        return true
    }

    /** Pré-visualização automática (opção): muda a janela para o canal focado após uma pausa curta. */
    private var previewTask: Runnable? = null

    private fun schedulePreview(pos: Int) {
        previewTask?.let { handler.removeCallbacks(it) }
        val items = ovChannelAdapter.items
        val ch = items.getOrNull(pos) ?: return
        if (ch.key == current?.key) return
        val group = ovGroups.getOrNull(ovGroupAdapter.selected)
        val r = Runnable {
            if (!overlayOpen) return@Runnable
            Session.list = items
            Session.index = pos
            prefs.lastGroup = group
            playCurrent()
        }
        previewTask = r
        handler.postDelayed(r, PREVIEW_DELAY)
    }

    private fun cancelPreview() {
        previewTask?.let { handler.removeCallbacks(it) }
        previewTask = null
    }

    private fun focusOverlayChannel() {
        val idx = ovChannelAdapter.items.indexOfFirst { it.key == current?.key }.coerceAtLeast(0)
        ovChannelsRv.scrollToPosition(idx)
        ovChannelsRv.post {
            ovChannelsRv.findViewHolderForAdapterPosition(idx)?.itemView?.requestFocus() ?: ovChannelsRv.requestFocus()
        }
    }

    /** Fecha a lista e volta a ecrã inteiro com o canal que está na janela. */
    private fun closeChannels() {
        if (!overlayOpen) return
        cancelPreview()
        overlay.visibility = View.GONE
        playerView.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        )
        root.setBackgroundColor(ContextCompat.getColor(this, android.R.color.black))
        playerView.useController = true
        if (current?.isRadio == true) radioLogo.visibility = View.VISIBLE
        if (player?.playerError != null && message.text.isNotEmpty()) message.visibility = View.VISIBLE
        playerView.requestFocus()
        current?.let { showInfo(it) }
    }

    /** Encolhe o vídeo (que continua a tocar) para o espaço 16:9 no canto do painel. */
    private fun placeVideoInSlot() {
        if (!overlayOpen) return
        val w = videoSlot.width
        if (w == 0) { overlay.post { placeVideoInSlot() }; return }
        val h = w * 9 / 16
        if (videoSlot.layoutParams.height != h) {
            videoSlot.layoutParams.height = h
            videoSlot.requestLayout()
            overlay.post { placeVideoInSlot() }
            return
        }
        val slot = IntArray(2).also { videoSlot.getLocationInWindow(it) }
        val base = IntArray(2).also { root.getLocationInWindow(it) }
        playerView.layoutParams = FrameLayout.LayoutParams(w, h).apply {
            leftMargin = slot[0] - base[0]
            topMargin = slot[1] - base[1]
        }
    }

    private fun showOverlayGroup(pos: Int, focusKey: String?) {
        if (pos !in ovGroups.indices) return
        ovGroupAdapter.select(pos, ovGroupsRv)
        val items = Catalog.channelsFor(this, ovGroups[pos])
        ovChannelAdapter.submit(items, withGroup = ovGroups[pos] == Catalog.favLabel(this))
        if (focusKey != null) {
            val idx = items.indexOfFirst { it.key == focusKey }.coerceAtLeast(0)
            ovChannelsRv.scrollToPosition(idx)
            ovChannelsRv.post {
                ovChannelsRv.findViewHolderForAdapterPosition(idx)?.itemView?.requestFocus()
                    ?: ovChannelsRv.requestFocus()
            }
        } else {
            ovChannelsRv.scrollToPosition(0)
            // sem foco (toque): continua a mostrar o canal que está a tocar
            if (!ovChannelsRv.hasFocus()) ovGuide.bind(current ?: items.firstOrNull())
        }
    }

    private fun focusOverlayGroup() {
        val pos = ovGroupAdapter.selected
        ovGroupsRv.scrollToPosition(pos)
        ovGroupsRv.post {
            ovGroupsRv.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus() ?: ovGroupsRv.requestFocus()
        }
    }

    /**
     * OK num canal da lista: se ainda não está na janela, pré-visualiza-o lá;
     * se já está (2.º OK), passa a ecrã inteiro.
     */
    private fun choose(pos: Int) {
        val items = ovChannelAdapter.items
        if (pos !in items.indices) return
        cancelPreview()
        if (items[pos].key == current?.key) {
            closeChannels()
            return
        }
        prefs.lastGroup = ovGroups.getOrNull(ovGroupAdapter.selected)
        Session.list = items
        Session.index = pos
        playCurrent()
        ovGuide.bind(items[pos]) // ao toque não há foco: o guia mostra o canal que passou a tocar
    }

    /**
     * Ao mudar de canal: só nome e número, pequeno, 3 s.
     * Com OK (controlos abertos): também o guia, enquanto os controlos estiverem visíveis.
     */
    private fun showInfo(ch: Channel, autoHide: Boolean = true, withEpg: Boolean = false) {
        if (isInPip() || overlayOpen) return
        infoName.text = ch.name
        infoMeta.text = getString(R.string.info_meta, Session.index + 1, Session.list.size, ch.group)
        epgBox.tag = withEpg
        if (withEpg) bindEpg(ch) else epgBox.visibility = View.GONE
        info.visibility = View.VISIBLE
        handler.removeCallbacks(hideInfo)
        if (autoHide) handler.postDelayed(hideInfo, 3000)
    }

    private fun toggleInfo() {
        if (info.visibility == View.VISIBLE) { handler.removeCallbacks(hideInfo); info.visibility = View.GONE }
        else current?.let { showInfo(it) }
    }

    private fun bindEpg(ch: Channel) {
        val t = System.currentTimeMillis()
        val (now, next) = EpgRepo.nowAndNext(ch, t)
        if (now == null && next == null) { epgBox.visibility = View.GONE; return }
        epgBox.visibility = View.VISIBLE
        if (now != null) {
            epgNow.text = getString(R.string.epg_now, now.title)
            epgRange.text = getString(R.string.epg_range, timeFmt.format(Date(now.start)), timeFmt.format(Date(now.stop)))
            epgProgress.progress = (((t - now.start).toDouble() / (now.stop - now.start)) * 1000).toInt().coerceIn(0, 1000)
            epgNow.visibility = View.VISIBLE
            (epgRange.parent as View).visibility = View.VISIBLE
            epgDesc.text = now.desc.orEmpty()
            epgDesc.visibility = if (now.desc.isNullOrBlank()) View.GONE else View.VISIBLE
        } else {
            epgNow.visibility = View.GONE
            (epgRange.parent as View).visibility = View.GONE
            epgDesc.visibility = View.GONE
        }
        if (next != null) {
            epgNext.text = getString(R.string.epg_next, timeFmt.format(Date(next.start)), next.title)
            epgNext.visibility = View.VISIBLE
        } else epgNext.visibility = View.GONE
    }

    private fun showMessage(text: String) {
        message.text = text
        // Com a lista aberta não tapa o ecrã; aparece ao voltar a ecrã inteiro
        message.visibility = if (overlayOpen) View.GONE else View.VISIBLE
    }

    // ---------- Comando da TV ----------

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN

        // "Largar" de uma tecla que já tratámos: não deixar chegar ao leitor (era isto que abria os controlos)
        if (event.action == KeyEvent.ACTION_UP && code == swallowedKey) {
            swallowedKey = -1
            return true
        }

        fun consume(action: () -> Unit): Boolean {
            if (down) {
                swallowedKey = code
                if (event.repeatCount == 0 || code in ZAP_KEYS) action()
            }
            return true
        }

        // Lista aberta: o comando navega na lista (Voltar fecha)
        if (overlayOpen) return super.dispatchKeyEvent(event)

        when (code) {
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> return consume { zap(+1) }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> return consume { zap(-1) }
            KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_GUIDE -> return consume { toggleInfo() }
        }

        // Controlos fechados: só OK/Selecionar os abre; ▲▼ mudam de canal; ◀▶ mostram o guia
        if (!playerView.isControllerFullyVisible && !isInPip()) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_UP -> return consume { zap(+1) }
                KeyEvent.KEYCODE_DPAD_DOWN -> return consume { zap(-1) }
                KeyEvent.KEYCODE_DPAD_LEFT -> return consume { openChannels() }
                KeyEvent.KEYCODE_DPAD_RIGHT -> return consume { toggleInfo() }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
                KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BUTTON_A ->
                    return consume { playerView.showController() }
                KeyEvent.KEYCODE_DPAD_UP_LEFT, KeyEvent.KEYCODE_DPAD_UP_RIGHT,
                KeyEvent.KEYCODE_DPAD_DOWN_LEFT, KeyEvent.KEYCODE_DPAD_DOWN_RIGHT -> return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // ---------- Telemóvel: deslizar para mudar de canal ----------

    private val gestures by lazy {
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            /**
             * Telemóvel, 1.º toque no vídeo: só as setas (sem escurecer). Com as setas à vista, o toque segue
             * para o leitor e abre os controlos completos; com os controlos abertos, fecha-os (como antes).
             */
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (isTv || overlayOpen || isInPip() || playerView.isControllerFullyVisible || arrowsOnly) return false
                if (isOver(zap, e) || isOver(backMenu, e) || isOver(message, e)) return false
                showArrowsOnly()
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                val start = e1 ?: return false
                val dy = e2.y - start.y
                val dx = e2.x - start.x
                val minDist = 80 * resources.displayMetrics.density
                if (overlayOpen) return false
                if (dx > minDist && abs(dx) > abs(dy) * 1.5f && start.x < resources.displayMetrics.widthPixels * 0.2f) {
                    openChannels() // deslizar a partir da margem esquerda
                    return true
                }
                if (!isTv && dx < -minDist && abs(dx) > abs(dy) * 1.5f) {
                    toggleGuide() // deslizar para a esquerda: abre/fecha o guia
                    return true
                }
                if (abs(dy) > abs(dx) * 1.5f && abs(dy) > minDist && abs(vy) > 600) {
                    zap(if (dy < 0) +1 else -1) // deslizar para cima = canal seguinte
                    return true
                }
                return false
            }
        })
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val handled = !isInPip() && gestures.onTouchEvent(ev)
        // Gesto já usado (mudar de canal, guia, lista): o leitor não o pode ver como um toque,
        // senão abre os controlos e escurece o ecrã. Recebe um "cancelar" em vez do "largar".
        if (handled && ev.actionMasked == MotionEvent.ACTION_UP) {
            val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    // ---------- Picture-in-Picture (janela flutuante, telemóvel/tablet) ----------

    private var pipReceiverOn = false

    /** Botões da janela flutuante: canal anterior · pausa/continuar · canal seguinte. */
    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.getIntExtra(PIP_EXTRA, 0)) {
                PIP_PREV -> zap(-1)
                PIP_NEXT -> zap(+1)
                PIP_TOGGLE -> player?.let { if (it.isPlaying) it.pause() else it.play() }
            }
            updatePipParams()
        }
    }

    private fun pipSupported(): Boolean =
        !isTv && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    private fun pipAction(code: Int, icon: Int, title: Int): RemoteAction {
        val pi = PendingIntent.getBroadcast(
            this, code, Intent(PIP_ACTION).setPackage(packageName).putExtra(PIP_EXTRA, code),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return RemoteAction(Icon.createWithResource(this, icon), getString(title), getString(title), pi)
    }

    private fun pipParams(): PictureInPictureParams? {
        if (!pipSupported()) return null
        val playing = player?.isPlaying == true
        val b = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .setActions(listOf(
                pipAction(PIP_PREV, R.drawable.ic_pip_prev, R.string.pip_prev),
                if (playing) pipAction(PIP_TOGGLE, R.drawable.ic_pip_pause, R.string.pip_pause)
                else pipAction(PIP_TOGGLE, R.drawable.ic_pip_play, R.string.pip_play),
                pipAction(PIP_NEXT, R.drawable.ic_pip_next, R.string.pip_next),
            ))
        // Android 12+: entra sozinho na janela ao sair da app (gesto ou Home), com animação suave
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            b.setAutoEnterEnabled(playing && current?.isRadio != true)
            b.setSeamlessResizeEnabled(true)
        }
        return b.build()
    }

    private fun updatePipParams() {
        val p = pipParams() ?: return
        runCatching { setPictureInPictureParams(p) }
    }

    /** Botão "Janela flutuante" ou sair da app enquanto há vídeo a tocar. */
    private fun enterPip(): Boolean {
        val p = pipParams() ?: return false
        if (isInPip()) return true
        closeChannels()
        playerView.hideController()
        return runCatching { enterPictureInPictureMode(p) }.getOrDefault(false)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Android 12+ trata disto sozinho (setAutoEnterEnabled)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return
        val ch = current ?: return
        if (ch.isRadio || player?.isPlaying != true) return
        enterPip()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            if (overlayOpen) closeChannels() // entrada automática (Android 12+) com a lista aberta
            playerView.hideController()
            info.visibility = View.GONE
            arrowsVisibility = View.GONE
            message.visibility = View.GONE
        }
        playerView.useController = !isInPictureInPictureMode
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (overlayOpen) overlay.post { placeVideoInSlot() }
    }

    private fun isInPip() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode

    companion object {
        private const val MAX_RETRIES = 3
        private const val ZAP_DEBOUNCE_MS = 300L
        private const val EPG_AFTER_ZAP_MS = 1500L
        private const val ARROWS_MS = 5000L
        private const val PIP_ACTION = "pt.nuno.sintonia.PIP"
        private const val PIP_EXTRA = "acao"
        private const val PIP_PREV = 1
        private const val PIP_TOGGLE = 2
        private const val PIP_NEXT = 3
        private const val PREVIEW_DELAY = 700L
        /** Teclas que repetem quando mantidas premidas (zapping rápido). */
        private val ZAP_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN,
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN,
        )
    }
}
