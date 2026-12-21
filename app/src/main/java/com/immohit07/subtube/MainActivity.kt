package com.immohit07.subtube

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var etUrl: TextInputEditText
    private lateinit var chipGroup: ChipGroup
    private lateinit var tvQualityHint: TextView
    private lateinit var tvAudioInfo: TextView
    private lateinit var btnDownload: MaterialButton
    private lateinit var btnCheck: MaterialButton
    private lateinit var btnCancel: MaterialButton
    private lateinit var btnUpdate: MaterialButton
    private lateinit var btnPlay: MaterialButton
    private lateinit var tvStatus: TextView
    private lateinit var tvTitle: TextView
    private lateinit var tvVideoDetail: TextView
    private lateinit var tvAudioLabel: TextView
    private lateinit var tvAudioDetail: TextView
    private lateinit var tvSubLabel: TextView
    private lateinit var tvSubDetail: TextView
    private lateinit var tvLogs: TextView
    private lateinit var pbVideo: LinearProgressIndicator
    private lateinit var pbAudio: LinearProgressIndicator
    private lateinit var pbSub: LinearProgressIndicator

    private var lastSavedUri: Uri? = null
    private var renderedQualities: List<QualityOption> = emptyList()
    private var lastAutoCheckedUrl: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etUrl = findViewById(R.id.etUrl)
        chipGroup = findViewById(R.id.chipGroupQuality)
        tvQualityHint = findViewById(R.id.tvQualityHint)
        tvAudioInfo = findViewById(R.id.tvAudioInfo)
        btnDownload = findViewById(R.id.btnDownload)
        btnCheck = findViewById(R.id.btnCheck)
        btnCheck.visibility = View.GONE
        btnCancel = findViewById(R.id.btnCancel)
        btnUpdate = findViewById(R.id.btnUpdate)
        btnPlay = findViewById(R.id.btnPlay)
        tvStatus = findViewById(R.id.tvStatus)
        tvTitle = findViewById(R.id.tvTitle)
        tvVideoDetail = findViewById(R.id.tvVideoDetail)
        tvAudioLabel = findViewById(R.id.tvAudioLabel)
        tvAudioDetail = findViewById(R.id.tvAudioDetail)
        tvSubLabel = findViewById(R.id.tvSubLabel)
        tvSubDetail = findViewById(R.id.tvSubDetail)
        tvLogs = findViewById(R.id.tvLogs)
        pbVideo = findViewById(R.id.pbVideo)
        pbAudio = findViewById(R.id.pbAudio)
        pbSub = findViewById(R.id.pbSub)

        etUrl.doAfterTextChanged { ed ->
            val url = SubTubeEngine.extractUrl(ed?.toString().orEmpty())
            if (url.length >= 18 && SubTubeEngine.isYouTubeUrl(url) && url != lastAutoCheckedUrl) {
                if (SubTubeEngine.state.value.engineReady && !SubTubeEngine.state.value.busy) {
                    lastAutoCheckedUrl = url
                    SubTubeEngine.fetchQualities(url)
                }
            }
        }

        findViewById<MaterialButton>(R.id.btnPaste).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val txt = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            if (txt.isNotBlank()) {
                val url = SubTubeEngine.extractUrl(txt)
                lastAutoCheckedUrl = url
                etUrl.setText(url)
                btnCheck.performClick()
                SubTubeEngine.fetchQualities(url)
            } else Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
        }

        btnCheck.setOnClickListener {
            val url = SubTubeEngine.extractUrl(etUrl.text?.toString().orEmpty())
            lastAutoCheckedUrl = url
            SubTubeEngine.fetchQualities(url)
        }

        findViewById<MaterialButton>(R.id.btnClear).setOnClickListener {
            lastAutoCheckedUrl = ""
            etUrl.setText("")
            SubTubeEngine.clearQualities()
        }

        btnDownload.setOnClickListener {
            val raw = etUrl.text?.toString().orEmpty()
            val sel = selectedQualityOption()
            if (sel == null && SubTubeEngine.state.value.qualities.isEmpty()) SubTubeEngine.fetchQualities(raw)
            else SubTubeEngine.startDownload(this, raw, sel)
        }

        btnCancel.setOnClickListener { SubTubeEngine.cancel() }
        btnUpdate.setOnClickListener { SubTubeEngine.updateEngine(this) }
        btnPlay.setOnClickListener {
            val uri = lastSavedUri ?: return@setOnClickListener
            try {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "video/*")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }, "Play Video"))
            } catch (_: Exception) {
                Toast.makeText(this, "Check Downloads/SubTube folder", Toast.LENGTH_SHORT).show()
            }
        }

        handleShareIntent(intent)
        observeState()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val url = SubTubeEngine.extractUrl(intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty())
            if (url.isNotBlank()) {
                lastAutoCheckedUrl = url
                etUrl.setText(url)
                SubTubeEngine.fetchQualities(url)
            }
        }
    }

    private fun selectedQualityOption(): QualityOption? {
        val id = chipGroup.checkedChipId
        return if (id == View.NO_ID) null else chipGroup.findViewById<Chip>(id)?.tag as? QualityOption
    }

    private fun renderQualityChips(options: List<QualityOption>) {
        chipGroup.removeAllViews()
        var defId = View.NO_ID
        var lastId = View.NO_ID
        for (opt in options) {
            val chip = layoutInflater.inflate(R.layout.item_quality_chip, chipGroup, false) as Chip
            chip.id = View.generateViewId()
            chip.text = opt.label
            chip.tag = opt
            chipGroup.addView(chip)
            if (opt.qualityP == 720) defId = chip.id
            lastId = chip.id
        }
        val pick = if (defId != View.NO_ID) defId else lastId
        if (pick != View.NO_ID) chipGroup.check(pick)
    }

    private fun observeState() {
        lifecycleScope.launch {
            SubTubeEngine.state.collect { st ->
                tvStatus.text = st.status
                tvTitle.text = st.title
                tvTitle.visibility = if (st.title.isNotBlank()) View.VISIBLE else View.GONE
                tvAudioInfo.text = st.audioInfo
                tvAudioLabel.text = st.audioInfo.replace("Audio: ", "Audio (") + ")"
                if (st.qualities != renderedQualities) {
                    renderedQualities = st.qualities
                    renderQualityChips(st.qualities)
                }
                tvQualityHint.visibility = if (st.qualities.isEmpty()) View.VISIBLE else View.GONE
                tvQualityHint.text = if (st.fetchingQualities) "Fetching available qualities..."
                    else "Paste a YouTube link to load available qualities."
                pbVideo.setProgressCompat(st.videoProgress, true)
                tvVideoDetail.text = st.videoDetail
                pbAudio.setProgressCompat(st.audioProgress, true)
                tvAudioDetail.text = st.audioDetail
                tvSubLabel.text = st.subLabel
                pbSub.setProgressCompat(st.subProgress, true)
                tvSubDetail.text = st.subDetail
                tvLogs.text = st.logs
                btnCheck.isEnabled = st.engineReady && !st.busy
                btnDownload.isEnabled = st.engineReady && !st.busy
                btnDownload.text = if (st.qualities.isEmpty()) "Check Qualities" else "Download + Subtitles"
                btnUpdate.isEnabled = st.engineReady && !st.busy
                btnCancel.visibility = if (st.busy) View.VISIBLE else View.GONE
                lastSavedUri = st.savedUri
                btnPlay.visibility = if (st.savedUri != null) View.VISIBLE else View.GONE
                if (st.busy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }
}
