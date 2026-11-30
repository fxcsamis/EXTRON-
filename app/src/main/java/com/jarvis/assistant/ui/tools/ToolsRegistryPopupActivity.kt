package com.jarvis.assistant.ui.tools

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.jarvis.assistant.R
import com.jarvis.assistant.automation.tools.PersistentToolRegistry
import com.jarvis.assistant.automation.tools.ToolAvailability
import com.jarvis.assistant.automation.tools.ToolRegistryDocument
import com.jarvis.assistant.automation.tools.ToolRegistryEntry
import java.util.Locale

/**
 * Searchable, categorized floating popup window displaying ARKITAK's live Persistent Tool Registry.
 * Opened directly on screen by `tool_registry(action="show_popup")` so users can browse every indexed tool,
 * see real availability status (Ready / Shizuku / Accessibility / Permission / Unlock / Network), and inspect usage.
 */
class ToolsRegistryPopupActivity : ComponentActivity() {

    companion object {
        const val EXTRA_CATEGORY = "extra_category"
        const val EXTRA_QUERY = "extra_query"
        const val EXTRA_STATUS = "extra_status"

        private const val STATUS_ALL = "all"
        private const val STATUS_READY = "ready"
        private const val STATUS_GATED = "gated"

        fun createIntent(
            context: Context,
            category: String = "",
            query: String = "",
            statusFilter: String = STATUS_ALL
        ): Intent = Intent(context.applicationContext, ToolsRegistryPopupActivity::class.java).apply {
            if (category.isNotBlank()) putExtra(EXTRA_CATEGORY, category.trim())
            if (query.isNotBlank()) putExtra(EXTRA_QUERY, query.trim())
            if (statusFilter.isNotBlank()) putExtra(EXTRA_STATUS, statusFilter.trim())
        }
    }

    private val paletteBgCard = Color.parseColor("#F0061329")
    private val paletteBgInner = Color.parseColor("#CC0A1D3B")
    private val paletteBgChip = Color.parseColor("#660E2752")
    private val paletteBgChipSelected = Color.parseColor("#4438BDF8")
    private val paletteBorder = Color.parseColor("#6622D3EE")
    private val paletteBorderSelected = Color.parseColor("#FF38BDF8")
    private val paletteCyan = Color.parseColor("#38BDF8")
    private val paletteTextPrimary = Color.parseColor("#F1F7FF")
    private val paletteTextMuted = Color.parseColor("#94B3D8")
    private val paletteReady = Color.parseColor("#22C55E")
    private val paletteAmber = Color.parseColor("#F59E0B")
    private val paletteOrange = Color.parseColor("#FB923C")
    private val paletteSlate = Color.parseColor("#64748B")

    private var currentDoc: ToolRegistryDocument = ToolRegistryDocument()
    private var selectedStatus: String = STATUS_ALL
    private var selectedCategory: String = ""
    private var searchQuery: String = ""
    private val expandedIds = HashSet<String>()

    private lateinit var tvSubtitle: TextView
    private lateinit var etSearch: EditText
    private lateinit var btnClearSearch: TextView
    private lateinit var statusStrip: LinearLayout
    private lateinit var categoryStrip: LinearLayout
    private lateinit var recyclerView: RecyclerView
    private lateinit var emptyStateBox: LinearLayout
    private lateinit var adapter: ToolRowAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            val lp = attributes
            lp.dimAmount = 0.68f
            lp.width = WindowManager.LayoutParams.MATCH_PARENT
            lp.height = WindowManager.LayoutParams.MATCH_PARENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                lp.blurBehindRadius = 44
            }
            attributes = lp
        }

        consumeIntentExtras(intent)
        setContentView(buildUi())
        reloadRegistry(refreshLive = true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeIntentExtras(intent)
        if (::etSearch.isInitialized) {
            etSearch.setText(searchQuery)
            reloadRegistry(refreshLive = true)
        }
    }

    private fun consumeIntentExtras(i: Intent?) {
        selectedCategory = i?.getStringExtra(EXTRA_CATEGORY)?.trim().orEmpty()
        searchQuery = i?.getStringExtra(EXTRA_QUERY)?.trim().orEmpty()
        val rawStatus = i?.getStringExtra(EXTRA_STATUS)?.trim()?.lowercase(Locale.ROOT).orEmpty()
        selectedStatus = when (rawStatus) {
            STATUS_READY, "available" -> STATUS_READY
            STATUS_GATED, "needs_action", "unavailable" -> STATUS_GATED
            else -> STATUS_ALL
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun applyRipple(v: View) {
        val out = TypedValue()
        if (theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)) {
            v.foreground = ContextCompat.getDrawable(this, out.resourceId)
        }
    }

    private fun buildUi(): View {
        val rootScrim = FrameLayout(this).apply {
            tag = "tools_popup_scrim"
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#66020817"))
            setOnClickListener { finish() }
        }

        val dm = resources.displayMetrics
        val cardWidth = if (dm.widthPixels > 0) {
            minOf((dm.widthPixels * 0.94f).toInt(), dp(620))
        } else {
            dp(540)
        }
        val maxCardHeight = if (dm.heightPixels > 0) {
            (dm.heightPixels * 0.84f).toInt()
        } else {
            dp(640)
        }

        val card = LinearLayout(this).apply {
            tag = "tools_popup_card"
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            elevation = dp(18).toFloat()
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(paletteBgCard, Color.parseColor("#EC040D1E"))
            ).apply {
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), paletteBorder)
            }
            isClickable = true
            isFocusable = true
        }

        // Top Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        titleCol.addView(TextView(this).apply {
            text = getString(R.string.tools_popup_eyebrow)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.14f
            setTextColor(paletteCyan)
        })
        titleCol.addView(TextView(this).apply {
            tag = "tools_popup_title"
            text = getString(R.string.tools_popup_title)
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(paletteTextPrimary)
        })
        tvSubtitle = TextView(this).apply {
            tag = "tools_popup_subtitle"
            text = getString(R.string.tools_popup_loading)
            textSize = 12f
            setTextColor(paletteTextMuted)
        }
        titleCol.addView(tvSubtitle)
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val btnClose = ImageButton(this).apply {
            tag = "tools_popup_close"
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            contentDescription = getString(R.string.tools_popup_close_desc)
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            imageTintList = ColorStateList.valueOf(paletteTextPrimary)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(paletteBgChip)
                setStroke(dp(1), paletteBorder)
            }
            applyRipple(this)
            setOnClickListener { finish() }
        }
        header.addView(btnClose, LinearLayout.LayoutParams(dp(48), dp(48)))
        card.addView(header)

        // Search Bar
        val searchBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(2), dp(6), dp(2))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(paletteBgInner)
                setStroke(dp(1), paletteBorder)
            }
        }
        etSearch = EditText(this).apply {
            tag = "tools_popup_search"
            hint = getString(R.string.tools_popup_search_hint)
            setText(searchQuery)
            setTextColor(paletteTextPrimary)
            setHintTextColor(paletteTextMuted)
            textSize = 13.5f
            background = null
            maxLines = 1
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            minimumHeight = dp(48)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    searchQuery = s?.toString().orEmpty()
                    btnClearSearch.visibility = if (searchQuery.isBlank()) View.GONE else View.VISIBLE
                    applyFilters()
                }
            })
        }
        btnClearSearch = TextView(this).apply {
            tag = "tools_popup_clear_search"
            text = "✕"
            textSize = 14f
            gravity = Gravity.CENTER
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            contentDescription = getString(R.string.tools_popup_clear_search_desc)
            setTextColor(paletteTextMuted)
            visibility = if (searchQuery.isBlank()) View.GONE else View.VISIBLE
            applyRipple(this)
            setOnClickListener {
                etSearch.setText("")
            }
        }
        searchBox.addView(etSearch, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        searchBox.addView(btnClearSearch, LinearLayout.LayoutParams(dp(48), dp(48)))
        card.addView(
            searchBox,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        )

        // Status filter strip (All / Ready / Gated)
        statusStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val statusScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(statusStrip)
        }
        card.addView(
            statusScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        )

        // Category chips strip
        categoryStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val categoryScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(categoryStrip)
        }
        card.addView(
            categoryScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        )

        // List container (RecyclerView + Empty State)
        val listHolder = FrameLayout(this)
        adapter = ToolRowAdapter()
        recyclerView = RecyclerView(this).apply {
            tag = "tools_popup_list"
            layoutManager = LinearLayoutManager(this@ToolsRegistryPopupActivity)
            this.adapter = this@ToolsRegistryPopupActivity.adapter
            clipToPadding = false
            setPadding(0, dp(4), 0, dp(4))
        }
        listHolder.addView(
            recyclerView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        emptyStateBox = LinearLayout(this).apply {
            tag = "tools_popup_empty"
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(16), dp(24), dp(16), dp(24))
            addView(TextView(this@ToolsRegistryPopupActivity).apply {
                text = "⌕"
                textSize = 28f
                setTextColor(paletteCyan)
                gravity = Gravity.CENTER
            })
            addView(TextView(this@ToolsRegistryPopupActivity).apply {
                text = getString(R.string.tools_popup_empty_title)
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(paletteTextPrimary)
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(4))
            })
            addView(TextView(this@ToolsRegistryPopupActivity).apply {
                text = getString(R.string.tools_popup_empty_hint)
                textSize = 12.5f
                setTextColor(paletteTextMuted)
                gravity = Gravity.CENTER
            })
            addView(TextView(this@ToolsRegistryPopupActivity).apply {
                tag = "tools_popup_reset_filters"
                text = getString(R.string.tools_popup_reset_filters)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minimumWidth = dp(48)
                minimumHeight = dp(48)
                setPadding(dp(18), dp(10), dp(18), dp(10))
                setTextColor(paletteCyan)
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(paletteBgChip)
                    setStroke(dp(1), paletteCyan)
                }
                applyRipple(this)
                setOnClickListener {
                    selectedCategory = ""
                    selectedStatus = STATUS_ALL
                    etSearch.setText("")
                    rebuildFilterChips()
                    applyFilters()
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            })
        }
        listHolder.addView(
            emptyStateBox,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        card.addView(
            listHolder,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(8)
            }
        )

        // Footer buttons
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        val btnRefresh = TextView(this).apply {
            tag = "tools_popup_refresh"
            text = getString(R.string.tools_popup_refresh)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setTextColor(paletteCyan)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(paletteBgChip)
                setStroke(dp(1), paletteBorder)
            }
            applyRipple(this)
            setOnClickListener { reloadRegistry(refreshLive = true) }
        }
        val btnDone = TextView(this).apply {
            tag = "tools_popup_done"
            text = getString(R.string.tools_popup_done)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(20), dp(10), dp(20), dp(10))
            setTextColor(Color.parseColor("#041222"))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(paletteCyan)
            }
            applyRipple(this)
            setOnClickListener { finish() }
        }
        footer.addView(btnRefresh, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        footer.addView(
            btnDone,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(10)
            }
        )
        card.addView(
            footer,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        )

        val cardLp = FrameLayout.LayoutParams(cardWidth, maxCardHeight, Gravity.CENTER)
        rootScrim.addView(card, cardLp)

        ViewCompat.setOnApplyWindowInsetsListener(rootScrim) { v, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        return rootScrim
    }

    internal fun reloadRegistry(refreshLive: Boolean) {
        currentDoc = if (refreshLive) {
            PersistentToolRegistry.refreshAvailability(applicationContext)
        } else {
            PersistentToolRegistry.getCachedOrSync(applicationContext)
        }
        rebuildFilterChips()
        applyFilters()
    }

    private fun makeChip(
        label: String,
        selected: Boolean,
        accentColor: Int = paletteCyan,
        tagValue: String,
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        tag = tagValue
        text = label
        textSize = 12f
        typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        gravity = Gravity.CENTER
        minimumWidth = dp(48)
        minimumHeight = dp(40)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        setTextColor(if (selected) paletteTextPrimary else paletteTextMuted)
        background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(if (selected) ((accentColor and 0x00FFFFFF) or 0x38000000) else paletteBgChip)
            setStroke(dp(1), if (selected) accentColor else Color.parseColor("#3338BDF8"))
        }
        applyRipple(this)
        setOnClickListener { onClick() }
    }

    private fun rebuildFilterChips() {
        val all = currentDoc.tools.values
        val readyCount = all.count { it.availabilityStatus == ToolAvailability.AVAILABLE }
        val gatedCount = all.size - readyCount

        statusStrip.removeAllViews()
        val statuses = listOf(
            Triple(STATUS_ALL, "All (${all.size})", paletteCyan),
            Triple(STATUS_READY, "Ready ($readyCount)", paletteReady),
            Triple(STATUS_GATED, "Needs Setup ($gatedCount)", paletteAmber)
        )
        statuses.forEachIndexed { idx, (key, label, color) ->
            val chip = makeChip(
                label = label,
                selected = selectedStatus == key,
                accentColor = color,
                tagValue = "tools_popup_status_$key"
            ) {
                selectedStatus = key
                rebuildFilterChips()
                applyFilters()
            }
            statusStrip.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (idx > 0) leftMargin = dp(8)
            })
        }

        categoryStrip.removeAllViews()
        val categories = all.groupingBy { it.category }.eachCount().toList().sortedBy { it.first }
        val allCatChip = makeChip(
            label = "All Categories",
            selected = selectedCategory.isBlank(),
            tagValue = "tools_popup_cat_all"
        ) {
            selectedCategory = ""
            rebuildFilterChips()
            applyFilters()
        }
        categoryStrip.addView(allCatChip)
        for ((cat, count) in categories) {
            val chip = makeChip(
                label = "${formatCategoryLabel(cat)} ($count)",
                selected = selectedCategory.equals(cat, ignoreCase = true),
                tagValue = "tools_popup_cat_$cat"
            ) {
                selectedCategory = if (selectedCategory.equals(cat, ignoreCase = true)) "" else cat
                rebuildFilterChips()
                applyFilters()
            }
            categoryStrip.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(8)
            })
        }
    }

    private fun applyFilters() {
        val all = currentDoc.tools.values
        val readyTotal = all.count { it.availabilityStatus == ToolAvailability.AVAILABLE }
        val q = searchQuery.trim().lowercase(Locale.ROOT)
        val filtered = all.filter { entry ->
            val matchesStatus = when (selectedStatus) {
                STATUS_READY -> entry.availabilityStatus == ToolAvailability.AVAILABLE
                STATUS_GATED -> entry.availabilityStatus != ToolAvailability.AVAILABLE
                else -> true
            }
            val matchesCategory = selectedCategory.isBlank() || entry.category.equals(selectedCategory, ignoreCase = true)
            val matchesQuery = q.isBlank() ||
                entry.name.lowercase(Locale.ROOT).contains(q) ||
                entry.category.lowercase(Locale.ROOT).contains(q) ||
                entry.purpose.lowercase(Locale.ROOT).contains(q) ||
                entry.capabilities.any { it.lowercase(Locale.ROOT).contains(q) }
            matchesStatus && matchesCategory && matchesQuery
        }.sortedWith(
            compareBy<ToolRegistryEntry>(
                { it.category.lowercase(Locale.ROOT) },
                { it.availabilityStatus != ToolAvailability.AVAILABLE },
                { it.name.lowercase(Locale.ROOT) }
            )
        )

        tvSubtitle.text = getString(
            R.string.tools_popup_subtitle_fmt,
            filtered.size,
            all.size,
            readyTotal
        )
        adapter.submit(filtered)
        val isEmpty = filtered.isEmpty()
        recyclerView.visibility = if (isEmpty) View.GONE else View.VISIBLE
        emptyStateBox.visibility = if (isEmpty) View.VISIBLE else View.GONE
    }

    private fun formatCategoryLabel(raw: String): String = raw
        .split('_')
        .filter { it.isNotBlank() }
        .joinToString(" ") { part ->
            part.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
        }
        .ifBlank { "General" }

    private fun badgeStyle(status: ToolAvailability): Pair<String, Int> = when (status) {
        ToolAvailability.AVAILABLE -> "READY" to paletteReady
        ToolAvailability.NEEDS_SHIZUKU -> "SHIZUKU" to paletteAmber
        ToolAvailability.NEEDS_ACCESSIBILITY -> "ACCESSIBILITY" to paletteAmber
        ToolAvailability.NEEDS_PERMISSION -> "PERMISSION" to paletteOrange
        ToolAvailability.LOCKED_PREREQ -> "UNLOCK" to paletteCyan
        ToolAvailability.NEEDS_NETWORK -> "NETWORK" to paletteSlate
        ToolAvailability.UNAVAILABLE -> "OFF" to paletteSlate
        ToolAvailability.REMOVED -> "REMOVED" to paletteSlate
    }

    private inner class ToolRowAdapter : RecyclerView.Adapter<ToolRowAdapter.Holder>() {
        private val items = ArrayList<ToolRegistryEntry>()

        fun submit(newItems: List<ToolRegistryEntry>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val container = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(8)
                }
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(paletteBgInner)
                    setStroke(dp(1), Color.parseColor("#3338BDF8"))
                }
                minimumHeight = dp(48)
                isClickable = true
                isFocusable = true
                applyRipple(this)
            }
            val topRow = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val tvName = TextView(parent.context).apply {
                textSize = 14f
                typeface = Typeface.MONOSPACE
                setTextColor(paletteTextPrimary)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val tvBadge = TextView(parent.context).apply {
                textSize = 10f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(8), dp(3), dp(8), dp(3))
            }
            topRow.addView(tvName, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            topRow.addView(tvBadge)

            val tvCategory = TextView(parent.context).apply {
                textSize = 11f
                setTextColor(paletteCyan)
                setPadding(0, dp(2), 0, dp(4))
            }
            val tvPurpose = TextView(parent.context).apply {
                textSize = 12.5f
                setTextColor(paletteTextMuted)
                setLineSpacing(0f, 1.15f)
            }
            val tvDetails = TextView(parent.context).apply {
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor("#BFDBFE"))
                setPadding(0, dp(8), 0, 0)
                visibility = View.GONE
            }

            container.addView(topRow)
            container.addView(tvCategory)
            container.addView(tvPurpose)
            container.addView(tvDetails)
            return Holder(container, tvName, tvBadge, tvCategory, tvPurpose, tvDetails)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val entry = items[position]
            val (badgeLabel, badgeColor) = badgeStyle(entry.availabilityStatus)
            val expanded = entry.id in expandedIds

            holder.root.tag = "tool_row_${entry.id}"
            holder.tvName.text = entry.name
            holder.tvBadge.text = badgeLabel
            holder.tvBadge.setTextColor(badgeColor)
            holder.tvBadge.background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor((badgeColor and 0x00FFFFFF) or 0x22000000)
                setStroke(dp(1), (badgeColor and 0x00FFFFFF) or 0x88000000.toInt())
            }
            holder.tvCategory.text = formatCategoryLabel(entry.category)
            holder.tvPurpose.text = entry.purpose
            holder.tvPurpose.maxLines = if (expanded) 12 else 2
            holder.tvPurpose.ellipsize = TextUtils.TruncateAt.END

            if (expanded) {
                val perms = if (entry.permissions.isEmpty()) "None" else entry.permissions.joinToString(", ")
                holder.tvDetails.text = buildString {
                    append("Call: ").append(entry.howToExecute.invocationFormat)
                    if (entry.availabilityNote.isNotBlank()) {
                        append("\nStatus: ").append(entry.availabilityNote)
                    }
                    append("\nPermissions: ").append(perms)
                }
                holder.tvDetails.visibility = View.VISIBLE
            } else {
                holder.tvDetails.visibility = View.GONE
            }

            holder.root.setOnClickListener {
                if (!expandedIds.add(entry.id)) {
                    expandedIds.remove(entry.id)
                }
                notifyItemChanged(holder.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION } ?: position)
            }
        }

        inner class Holder(
            val root: LinearLayout,
            val tvName: TextView,
            val tvBadge: TextView,
            val tvCategory: TextView,
            val tvPurpose: TextView,
            val tvDetails: TextView
        ) : RecyclerView.ViewHolder(root)
    }
}
