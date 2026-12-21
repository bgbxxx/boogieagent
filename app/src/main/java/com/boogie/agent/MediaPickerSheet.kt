package com.boogie.agent

import android.content.ContentUris
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object MediaPickerSheet {

    private val thumbCache = object : LruCache<Long, Bitmap>((Runtime.getRuntime().maxMemory() / 16 / 1024).toInt().coerceIn(4096, 16384)) {
        override fun sizeOf(key: Long, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }
    private val thumbExecutor = Executors.newFixedThreadPool(4)
    private val mainHandler = Handler(Looper.getMainLooper())

    private data class GalleryItem(
        val id: Long,
        val uri: Uri
    )

    fun show(
        activity: AppCompatActivity,
        pal: ExpressivePalette,
        hasGalleryAccess: Boolean,
        maxSelectable: Int,
        onRequestGalleryPermission: () -> Unit,
        onPickFiles: () -> Unit,
        onTakePhoto: () -> Unit,
        onDone: (List<Uri>) -> Unit,
        isPartialAccess: Boolean = false
    ) {
        val d = activity.resources.displayMetrics.density
        val dp: (Int) -> Int = { (it * d).toInt() }
        val screenW = activity.resources.displayMetrics.widthPixels
        val screenH = activity.resources.displayMetrics.heightPixels

        val dialog = BottomSheetDialog(activity)
        val dismissed = AtomicBoolean(false)

        fun applySpring(view: View) {
            view.setOnTouchListener { v, ev ->
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(80).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f)
                        .setInterpolator(OvershootInterpolator(2.0f)).setDuration(190).start()
                }
                false
            }
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(pal.bgSurface)
                cornerRadii = floatArrayOf(
                    dp(28).toFloat(), dp(28).toFloat(),
                    dp(28).toFloat(), dp(28).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (screenH * 0.68f).toInt()
            )
            setPadding(dp(12), dp(10), dp(12), dp(12))
        }

        // Верхняя ручка (drag handle)
        val handle = View(activity).apply {
            background = GradientDrawable().apply {
                setColor(pal.outlineVariant)
                cornerRadius = dp(4).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(10)
            }
        }
        root.addView(handle)

        val selectedUris = linkedSetOf<Uri>()

        // Верхняя панель: [Медиа] ... [Камера] [Файлы] [✓ Готово]
        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), dp(10))
        }

        val titleTv = TextView(activity).apply {
            text = "Медиа"
            textSize = 17f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        topBar.addView(titleTv)

        fun actionPill(iconRes: Int, label: String, bg: Int, fg: Int, onClick: () -> Unit): LinearLayout {
            return LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(11), dp(7), dp(12), dp(7))
                background = GradientDrawable().apply {
                    setColor(bg)
                    cornerRadius = dp(18).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(6) }
                applySpring(this)
                addView(ImageView(activity).apply {
                    setImageResource(iconRes)
                    setColorFilter(fg)
                    layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                        if (label.isNotEmpty()) marginEnd = dp(5)
                    }
                })
                if (label.isNotEmpty()) {
                    addView(TextView(activity).apply {
                        text = label
                        textSize = 12.5f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(fg)
                    })
                }
                setOnClickListener { onClick() }
            }
        }

        val cameraBtn = actionPill(R.drawable.ic_attach_camera, "", pal.surfaceContainerHigh, pal.onSurface) {
            dialog.dismiss()
            onTakePhoto()
        }
        val filesBtn = actionPill(R.drawable.ic_attach_file, "Файлы", pal.secondaryContainer, pal.onSecondaryContainer) {
            dialog.dismiss()
            onPickFiles()
        }

        lateinit var doneLabelTv: TextView
        val doneBtn = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(7), dp(13), dp(7))
            background = GradientDrawable().apply {
                setColor(pal.primary)
                cornerRadius = dp(18).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(6) }
            alpha = 0.4f
            isEnabled = false
            applySpring(this)
            addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_check)
                setColorFilter(pal.onPrimary)
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(5) }
            })
            doneLabelTv = TextView(activity).apply {
                text = "Готово"
                textSize = 12.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(pal.onPrimary)
            }
            addView(doneLabelTv)
            setOnClickListener {
                if (selectedUris.isEmpty()) return@setOnClickListener
                val result = selectedUris.toList()
                dialog.dismiss()
                onDone(result)
            }
        }

        fun updateDoneState() {
            val cnt = selectedUris.size
            doneBtn.isEnabled = cnt > 0
            doneBtn.alpha = if (cnt > 0) 1f else 0.4f
            doneLabelTv.text = if (cnt > 0) "Готово ($cnt)" else "Готово"
        }

        topBar.addView(cameraBtn)
        topBar.addView(filesBtn)
        topBar.addView(doneBtn)
        root.addView(topBar)

        var startGalleryLoad: (() -> Unit)? = null

        if (!hasGalleryAccess) {
            val emptyBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
                setPadding(dp(20), dp(24), dp(20), dp(24))
            }
            emptyBox.addView(TextView(activity).apply {
                text = "Нужен доступ к галерее, чтобы показывать фото прямо здесь"
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(pal.onSurfaceVariant)
                setPadding(0, 0, 0, dp(14))
            })
            emptyBox.addView(TextView(activity).apply {
                text = "Разрешить доступ к фото"
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(pal.onPrimary)
                setPadding(dp(18), dp(11), dp(18), dp(11))
                background = GradientDrawable().apply {
                    setColor(pal.primary)
                    cornerRadius = dp(22).toFloat()
                }
                applySpring(this)
                setOnClickListener {
                    dialog.dismiss()
                    onRequestGalleryPermission()
                }
            })
            root.addView(emptyBox)
        } else {
            if (isPartialAccess) {
                val partialBar = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(8), dp(10), dp(8))
                    background = GradientDrawable().apply {
                        setColor(pal.surfaceContainer)
                        cornerRadius = dp(16).toFloat()
                        setStroke(dp(1), pal.outlineVariant)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                }
                partialBar.addView(TextView(activity).apply {
                    text = "Выбран частичный доступ к фото"
                    textSize = 12f
                    setTextColor(pal.onSurfaceVariant)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    }
                })
                partialBar.addView(TextView(activity).apply {
                    text = "Выбрать ещё"
                    textSize = 12f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(pal.onSecondaryContainer)
                    setPadding(dp(11), dp(6), dp(11), dp(6))
                    background = GradientDrawable().apply {
                        setColor(pal.secondaryContainer)
                        cornerRadius = dp(14).toFloat()
                    }
                    applySpring(this)
                    setOnClickListener {
                        dialog.dismiss()
                        onRequestGalleryPermission()
                    }
                })
                root.addView(partialBar)
            }

            val items = mutableListOf<GalleryItem>()
            val cellGap = dp(4)
            val cellSize = ((screenW - dp(24) - cellGap * 3) / 4).coerceAtLeast(dp(72))

            class MediaVH(
                val container: FrameLayout,
                val imageView: ImageView,
                val borderView: View,
                val checkBadge: FrameLayout
            ) : RecyclerView.ViewHolder(container) {
                var boundId: Long = -1L
            }

            val adapter = object : RecyclerView.Adapter<MediaVH>() {
                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MediaVH {
                    val cell = FrameLayout(activity).apply {
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            cellSize
                        ).apply {
                            setMargins(cellGap / 2, cellGap / 2, cellGap / 2, cellGap / 2)
                        }
                    }

                    val imgWrap = FrameLayout(activity).apply {
                        layoutParams = FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT
                        )
                        background = GradientDrawable().apply {
                            setColor(pal.surfaceContainer)
                            cornerRadius = dp(12).toFloat()
                        }
                        clipToOutline = true
                        outlineProvider = object : ViewOutlineProvider() {
                            override fun getOutline(view: View, outline: Outline) {
                                outline.setRoundRect(0, 0, view.width, view.height, dp(12).toFloat())
                            }
                        }
                    }

                    val iv = ImageView(activity).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        layoutParams = FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT
                        )
                    }
                    imgWrap.addView(iv)
                    cell.addView(imgWrap)

                    val border = View(activity).apply {
                        background = GradientDrawable().apply {
                            setColor(Color.TRANSPARENT)
                            cornerRadius = dp(12).toFloat()
                            setStroke(dp(3), pal.primary)
                        }
                        visibility = View.GONE
                        layoutParams = FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT
                        )
                    }
                    cell.addView(border)

                    val badge = FrameLayout(activity).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(pal.primary)
                            setStroke(dp(2), pal.bgSurface)
                        }
                        visibility = View.GONE
                        layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.TOP or Gravity.END).apply {
                            topMargin = dp(6)
                            marginEnd = dp(6)
                        }
                        addView(ImageView(activity).apply {
                            setImageResource(R.drawable.ic_check)
                            setColorFilter(pal.onPrimary)
                            layoutParams = FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER)
                        })
                    }
                    cell.addView(badge)

                    return MediaVH(cell, iv, border, badge)
                }

                override fun getItemCount(): Int = items.size

                override fun onBindViewHolder(holder: MediaVH, position: Int) {
                    val item = items[position]
                    holder.boundId = item.id

                    fun renderSelection(animate: Boolean) {
                        val isSel = selectedUris.contains(item.uri)
                        holder.borderView.visibility = if (isSel) View.VISIBLE else View.GONE
                        holder.checkBadge.visibility = if (isSel) View.VISIBLE else View.GONE
                        val targetScale = if (isSel) 0.90f else 1f
                        val targetView = holder.imageView.parent as View
                        if (animate) {
                            targetView.animate().scaleX(targetScale).scaleY(targetScale).setDuration(130).start()
                        } else {
                            targetView.scaleX = targetScale
                            targetView.scaleY = targetScale
                        }
                    }
                    renderSelection(animate = false)

                    val cached = thumbCache.get(item.id)
                    if (cached != null) {
                        holder.imageView.setImageBitmap(cached)
                    } else {
                        holder.imageView.setImageDrawable(null)
                        thumbExecutor.execute {
                            if (activity.isFinishing || activity.isDestroyed || dismissed.get()) return@execute
                            val appResolver = activity.applicationContext.contentResolver
                            val bmp = try {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                    appResolver.loadThumbnail(item.uri, Size(260, 260), null)
                                } else {
                                    appResolver.openInputStream(item.uri)?.use { inp ->
                                        val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                                        BitmapFactory.decodeStream(inp, null, opts)
                                    }
                                }
                            } catch (_: Throwable) {
                                null
                            }
                            if (bmp != null) {
                                thumbCache.put(item.id, bmp)
                                mainHandler.post {
                                    if (!activity.isFinishing && !activity.isDestroyed && !dismissed.get() && holder.boundId == item.id) {
                                        holder.imageView.setImageBitmap(bmp)
                                    }
                                }
                            }
                        }
                    }

                    holder.container.setOnClickListener {
                        if (selectedUris.contains(item.uri)) {
                            selectedUris.remove(item.uri)
                        } else {
                            if (selectedUris.size >= maxSelectable) {
                                Toast.makeText(activity, if (maxSelectable <= 0) "Уже прикреплено максимум (6) вложений" else "Можно выбрать не больше $maxSelectable шт.", Toast.LENGTH_SHORT).show()
                                return@setOnClickListener
                            }
                            selectedUris.add(item.uri)
                        }
                        renderSelection(animate = true)
                        updateDoneState()
                    }
                }
            }

            val bodyFrame = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            }

            val rv = RecyclerView(activity).apply {
                layoutManager = GridLayoutManager(activity, 4)
                this.adapter = adapter
                setHasFixedSize(true)
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            bodyFrame.addView(rv)

            val statusBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(20), dp(24), dp(20), dp(24))
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            val statusTv = TextView(activity).apply {
                text = "Загружаю галерею…"
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(pal.onSurfaceVariant)
            }
            val grantMoreBtn = TextView(activity).apply {
                text = if (isPartialAccess) "Выбрать фото" else "Открыть файлы"
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(pal.onPrimary)
                setPadding(dp(16), dp(10), dp(16), dp(10))
                background = GradientDrawable().apply {
                    setColor(pal.primary)
                    cornerRadius = dp(20).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(12) }
                visibility = View.GONE
                applySpring(this)
                setOnClickListener {
                    dialog.dismiss()
                    if (isPartialAccess) onRequestGalleryPermission() else onPickFiles()
                }
            }
            statusBox.addView(statusTv)
            statusBox.addView(grantMoreBtn)
            bodyFrame.addView(statusBox)
            root.addView(bodyFrame)

            // Загружаем последние 160 фото из MediaStore строго ПОСЛЕ показа диалога (без гонки с dialog.isShowing)
            startGalleryLoad = {
                thumbExecutor.execute {
                    if (activity.isFinishing || activity.isDestroyed || dismissed.get()) return@execute
                    val appResolver = activity.applicationContext.contentResolver
                    val loaded = mutableListOf<GalleryItem>()
                    try {
                        val projection = arrayOf(MediaStore.Images.Media._ID)
                        val sortOrder = "${MediaStore.Images.Media.DATE_MODIFIED} DESC, ${MediaStore.Images.Media.DATE_ADDED} DESC"
                        appResolver.query(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                            projection,
                            null,
                            null,
                            sortOrder
                        )?.use { c ->
                            val idCol = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                            var count = 0
                            while (c.moveToNext() && count < 160) {
                                val id = c.getLong(idCol)
                                val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                                loaded.add(GalleryItem(id, uri))
                                count++
                            }
                        }
                    } catch (_: Exception) {}
                    mainHandler.post {
                        if (activity.isFinishing || activity.isDestroyed || dismissed.get()) return@post
                        items.clear()
                        items.addAll(loaded)
                        adapter.notifyDataSetChanged()
                        if (loaded.isEmpty()) {
                            statusTv.text = if (isPartialAccess) {
                                "Нет выбранных фото — разреши доступ к нужным снимкам"
                            } else {
                                "В галерее пока не найдено изображений"
                            }
                            grantMoreBtn.visibility = View.VISIBLE
                            statusBox.visibility = View.VISIBLE
                        } else {
                            statusBox.visibility = View.GONE
                        }
                    }
                }
            }
        }

        dialog.setOnDismissListener {
            dismissed.set(true)
        }
        dialog.setContentView(root)
        dialog.setOnShowListener {
            val sheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            sheet?.setBackgroundColor(Color.TRANSPARENT)
            if (sheet != null) {
                val behavior = BottomSheetBehavior.from(sheet)
                behavior.state = BottomSheetBehavior.STATE_EXPANDED
                behavior.skipCollapsed = true
            }
        }
        dialog.show()
        startGalleryLoad?.invoke()
    }
}
