package com.v2ray.ang.ui.main

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.geometry.*
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.GroupMapItem
import kotlin.math.*

private val StripBottom = HorizontalAlignmentLine { a, b -> maxOf(a, b) }

@Composable
private fun GroupMapItem.title() =
    if (id == AppConfig.ANDROMEDA_SUBSCRIPTION_ID) stringResource(R.string.fold_free) else remarks

@Composable
private fun GroupMapItem.shortTitle(): String {
    val name = remarks.substringAfter('|').trim().ifBlank { remarks }
    return when (name.lowercase()) {
        "all" -> stringResource(R.string.filter_config_all)
        "hamrah", "hamrah aval" -> stringResource(R.string.fold_hamrah)
        "irancel", "irancell" -> stringResource(R.string.fold_irancell)
        else -> name
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun GroupTabBar(
    tabs: SubscriptionLayout,
    selectedId: String?,
    expanded: String?,
    onExpandedChange: (String?) -> Unit,
    onTabClick: (String) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val owner = selectedId?.let { tabs.owner[it] ?: it }
    val parent = tabs.parents.firstOrNull { it.id == owner } ?: tabs.parents.firstOrNull() ?: return
    val children = tabs.children[parent.id].orEmpty()
    val pages = remember(parent, children) { listOf(parent) + children }
    val colors = MaterialTheme.colorScheme
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val scroll = rememberScrollState()
    val open = expanded == parent.id && children.isNotEmpty()
    val reveal = remember(parent.id) { mutableFloatStateOf(0f) }
    var settledOpen by remember(parent.id) { mutableStateOf(false) }
    var mounted by remember(parent.id) { mutableStateOf(false) }
    LaunchedEffect(parent.id, open) {
        if (open) mounted = true
        if (!open) settledOpen = false
        if (reveal.floatValue != (if (open) 1f else 0f)) animate(
            initialValue = reveal.floatValue, targetValue = if (open) 1f else 0f,
            animationSpec = spring(dampingRatio = .72f, stiffness = 330f),
        ) { value, _ -> reveal.floatValue = value.coerceIn(0f, 1f) }
        settledOpen = open
        mounted = open
    }
    val bounds = remember { mutableStateOf(Rect.Zero) }
    val outline = remember { Path() }
    val fill = remember(colors.primary) {
        Brush.verticalGradient(listOf(colors.primary.copy(.29f), colors.primary.copy(.12f)))
    }
    val shape = RoundedCornerShape(17.dp)
    val main = stringResource(R.string.fold_main)
    // Measure the list at full height during motion. Only its placement changes
    // until the drawer settles, when the final viewport is measured once.
    Layout(modifier = modifier.fillMaxSize().clipToBounds(), content = {
        val showTabs = tabs.pages.size > 1
        Column(Modifier.fillMaxWidth().then(if (showTabs) Modifier.padding(horizontal = 12.dp, vertical = 6.dp) else Modifier)
            .drawWithContent {
                val box = bounds.value
                if (!showTabs || box.isEmpty) {
                    drawContent()
                    return@drawWithContent
                }
                val extra = (size.height - box.height).coerceAtLeast(0f) * reveal.floatValue
                val dx = if (rtl) (scroll.value - scroll.maxValue).toFloat() else -scroll.value.toFloat()
                val edge = 1.dp.toPx()
                val rawLeft = box.left + dx
                val left = if (extra > 0f) {
                    rawLeft.coerceIn(edge, max(edge, size.width - edge - box.width))
                } else rawLeft
                val right = left + box.width
                val bottom = box.height + extra - 1.dp.toPx()
                val top = edge
                val radius = 17.dp.toPx()
                val path = outline.apply { reset() }
                val spread = ((reveal.floatValue - .12f) / .48f).coerceIn(0f, 1f)
                val l = left + (top - left) * spread
                val r = right + (size.width - top - right) * spread
                val neck = min(box.height + 5.dp.toPx(), bottom)
                if (spread == 0f) {
                    path.addRoundRect(RoundRect(Rect(left, top, right, bottom), CornerRadius(radius)))
                } else {
                    val bend = min(radius, (bottom - neck).coerceAtLeast(0f) * .45f)
                    val a = min(bend, abs(r - right) / 2)
                    val b = min(bend, abs(l - left) / 2)
                    val foot = min(radius, (bottom - neck) * .5f)
                    path.moveTo(left + radius, top)
                    path.lineTo(right - radius, top)
                    path.quadraticTo(right, top, right, top + radius)
                    path.lineTo(right, neck - a)
                    path.quadraticTo(right, neck, right + a, neck)
                    path.lineTo(r - a, neck)
                    path.quadraticTo(r, neck, r, neck + a)
                    path.lineTo(r, bottom - foot)
                    path.quadraticTo(r, bottom, r - foot, bottom)
                    path.lineTo(l + foot, bottom)
                    path.quadraticTo(l, bottom, l, bottom - foot)
                    path.lineTo(l, neck + b)
                    path.quadraticTo(l, neck, l + b, neck)
                    path.lineTo(left - b, neck)
                    path.quadraticTo(left, neck, left, neck - b)
                    path.lineTo(left, top + radius)
                    path.quadraticTo(left, top, left + radius, top)
                    path.close()
                }
                clipRect(bottom = bottom + top) {
                    drawPath(path, fill)
                    drawPath(path, colors.primary.copy(.91f), style = Stroke(1.3.dp.toPx()))
                    this@drawWithContent.drawContent()
                }
            }
    ) {
        if (showTabs) BoxWithConstraints(Modifier.fillMaxWidth().layout { measurable, c ->
            val strip = measurable.measure(c)
            layout(strip.width, strip.height, mapOf(StripBottom to strip.height)) { strip.place(0, 0) }
        }) {
          val available = maxWidth
          val inset = with(LocalDensity.current) { 1.dp.roundToPx() }
          // Consume only the part of a drag or fling that would clip the open tab.
          val edgeLock = remember(scroll, bounds, rtl, inset) {
              object : NestedScrollConnection {
                  override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                      val tab = bounds.value
                      val viewport = scroll.viewportSize
                      if (tab.isEmpty || viewport <= 0 || available.x == 0f) return Offset.Zero
                      val shift = if (rtl) scroll.value - scroll.maxValue else -scroll.value
                      val minDelta = (inset - tab.left - shift).coerceAtMost(0f)
                      val maxDelta = (viewport - inset - tab.right - shift).coerceAtLeast(0f)
                      val allowed = available.x.coerceIn(minDelta, maxDelta)
                      return Offset(available.x - allowed, 0f)
                  }
              }
          }
          val lock = if (open || mounted) Modifier.nestedScroll(edgeLock) else Modifier
          Row(lock.horizontalScroll(scroll)) {
            Row(Modifier.widthIn(min = available).padding(horizontal = 1.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                tabs.parents.forEach { item ->
                    key(item.id) {
                        val selected = item.id == parent.id
                        val hasMenu = !tabs.children[item.id].isNullOrEmpty()
                        val menuAction = stringResource(if (selected && open) R.string.fold_collapse else R.string.fold_expand)
                        val request = remember { BringIntoViewRequester() }
                        if (selected) LaunchedEffect(item.id, open, rtl) {
                            request.bringIntoView()
                        }
                        Row(
                            Modifier.then(if (selected) Modifier.onPlaced { layout ->
                                bounds.value = Rect(layout.positionInParent(), layout.size.toSize())
                            } else Modifier).bringIntoViewRequester(request)
                                .widthIn(max = (available - 2.dp).coerceAtLeast(0.dp))
                                .heightIn(min = 52.dp).clip(shape)
                                .then(if (selected) Modifier else Modifier.background(colors.surfaceContainer)
                                    .border(1.dp, colors.primary.copy(.44f), shape))
                                .padding(horizontal = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Row(
                                Modifier.weight(1f, fill = false).heightIn(min = 52.dp)
                                    .selectable(selected = selected, role = Role.Tab, interactionSource = null, indication = null) {
                                        if (item.id != selectedId) {
                                            if (!selected) onExpandedChange(null)
                                            onTabClick(item.id)
                                        }
                                    }.padding(horizontal = 8.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                            Canvas(Modifier.size(21.dp)) {
                                val w = size.width
                                val line = 1.6.dp.toPx()
                                for (i in 0..2) {
                                    val y = w * (.25f + i * .23f)
                                    val path = Path().apply {
                                        moveTo(w * .06f, y)
                                        lineTo(w * .5f, y + w * .2f)
                                        lineTo(w * .94f, y)
                                        if (i == 0) { lineTo(w * .5f, y - w * .2f); close() }
                                    }
                                    drawPath(path, colors.primary, style = Stroke(line, cap = StrokeCap.Round, join = StrokeJoin.Round))
                                }
                            }
                            Text(item.title(), Modifier.widthIn(max = 190.dp), color = colors.onSurface,
                                style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (hasMenu) Box(
                                Modifier.size(48.dp).clickable(interactionSource = null, indication = null, role = Role.Button, onClickLabel = menuAction) {
                                    onExpandedChange(if (selected && open) null else item.id)
                                    if (!selected) onTabClick(item.id)
                                }.semantics {
                                    contentDescription = "$menuAction ${item.remarks}"
                                }, contentAlignment = Alignment.Center,
                            ) { Canvas(Modifier.size(16.dp).graphicsLayer {
                                rotationZ = if (selected) reveal.floatValue * 180f else 0f
                            }) {
                                val d = size.width
                                val path = Path().apply {
                                    moveTo(d * .14f, d * .33f); lineTo(d * .5f, d * .69f); lineTo(d * .86f, d * .33f)
                                }
                                drawPath(path, colors.primary, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
                            } }
                        }
                    }
                }
            }
        }
        }
        if (children.isNotEmpty() && (open || mounted)) {
            Column(
                Modifier.fillMaxWidth().clipToBounds().graphicsLayer {
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                    alpha = ((reveal.floatValue - .35f) * 2f).coerceIn(0f,1f)
                }.padding(start = 9.dp, end = 9.dp, top = 7.dp, bottom = 10.dp)
            ) {
                Spacer(Modifier.height(8.dp))
                val titles = listOf(main) + children.map { it.shortTitle() }
                FoldChoices(pages, titles, selectedId, reveal, onTabClick)
            }
        }
        }
        Box(Modifier.fillMaxSize()) { content() }
    }) { parts, constraints ->
        val bar = parts[0].measure(constraints.copy(minHeight = 0))
        val full = bar.height
        val base = if (tabs.pages.size <= 1) 0 else
            bar[StripBottom].let { if (it == AlignmentLine.Unspecified) full else (it + 6.dp.roundToPx()).coerceIn(0, full) }
        val reserved = if (settledOpen && open) full else base
        val viewport = (constraints.maxHeight - reserved).coerceAtLeast(0)
        val pager = parts[1].measure(Constraints.fixed(constraints.maxWidth, viewport))
        layout(constraints.maxWidth, constraints.maxHeight) {
            val y = base + ((full - base) * reveal.floatValue).roundToInt()
            bar.placeWithLayer(0, 0)
            pager.placeWithLayer(0, y)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FoldChoices(
    pages: List<GroupMapItem>, titles: List<String>, selectedId: String?,
    reveal: State<Float>, onTabClick: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val current = pages.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
    val indicator by animateFloatAsState(current.toFloat(), spring(.72f, 340f), label = "choice")
    val chip = RoundedCornerShape(14.dp)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    BoxWithConstraints(Modifier.fillMaxWidth().clipToBounds()) {
        val gap = 5.dp
        val minWidth = 72.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        val width = maxOf(minWidth, (maxWidth - gap * (pages.size - 1)) / pages.size)
        Box(Modifier.horizontalScroll(rememberScrollState())) {
            Box(Modifier.matchParentSize().drawBehind {
                val stride = (width + gap).toPx()
                val position = indicator
                val distance = abs(position - current).coerceAtMost(1f)
                val stretch = 1f + .18f * sin(distance * PI.toFloat())
                val w = width.toPx() * stretch
                val middle = position * stride + width.toPx() / 2
                val x = if (rtl) size.width - middle else middle
                drawRoundRect(colors.primary, Offset(x - w/2, 0f), Size(w, size.height), CornerRadius(14.dp.toPx()))
            })
            Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                pages.forEachIndexed { index, item ->
                    key(item.id) {
                        val selected = index == current
                        val bring = remember { BringIntoViewRequester() }
                        LaunchedEffect(selected, width) { if (selected) bring.bringIntoView() }
                        Row(
                            Modifier.width(width).heightIn(min = 48.dp).bringIntoViewRequester(bring)
                                .graphicsLayer {
                                    val t = ((reveal.value - .42f) / .56f).coerceIn(0f, 1f)
                                    translationY = -18.dp.toPx() * (1f - t)
                                    translationX = (if (rtl) -1 else 1) * (current - index).coerceIn(-3,3) *
                                        size.width * .55f * (1f - t)
                                    compositingStrategy = CompositingStrategy.ModulateAlpha
                                    alpha = t
                                }.clip(chip)
                                .border(1.dp, colors.primary.copy(.46f), chip)
                                .selectable(selected, role = Role.Tab) { onTabClick(item.id) }
                                .padding(horizontal = 3.dp, vertical = 5.dp),
                            horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (selected) {
                                Canvas(Modifier.size(14.dp)) {
                                    val d = size.width
                                    val path = Path().apply {
                                        moveTo(.1f*d,.54f*d); lineTo(.38f*d,.8f*d); lineTo(.9f*d,.2f*d)
                                    }
                                    drawPath(path, colors.onPrimary, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
                                }
                                Spacer(Modifier.width(3.dp))
                            }
                            Text(titles[index], color = if (selected) colors.onPrimary else colors.onSurface,
                                style = MaterialTheme.typography.labelLarge, maxLines = 2,
                                overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}
