package com.pagepatch.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import org.jetbrains.compose.resources.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.pagepatch.AppState
import com.pagepatch.ui.res.*
import com.pagepatch.core.Rect
import com.pagepatch.core.forms.placedSignatures
import com.pagepatch.core.forms.signatureImageSize
import com.pagepatch.core.json.Json
import com.pagepatch.viewer.ViewerState
import java.io.File
import java.util.Base64
import kotlin.math.roundToInt

/** The drawing pad's own units: strokes are stored in a 300 × 100 box, y down, and scaled to where they are placed. */
const val PAD_WIDTH = 300.0
const val PAD_HEIGHT = 100.0
private const val INK_WIDTH = 2.5
private val INK_COLOR = listOf(0.1, 0.2, 0.5)
/** Width of a signature placed by a tap on the page, in points. */
private const val PLACED_WIDTH = 150.0
private val SignatureAccent = Color(0xFF8E24AA)

/** A signature kept for later: `signature` is an op's "ink" or "image" entry. */
class SavedSignature(val id: String, val signature: Json)

/** Signatures kept in the app's own storage, one JSON file each, newest first. */
class SignatureStore(private val dir: File) {
    fun list(): List<SavedSignature> = dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty().sortedByDescending { it.name }
        .mapNotNull { f -> runCatching { SavedSignature(f.name.removeSuffix(".json"), Json.parse(f.readText())) }.getOrNull() }

    /** Keeps `signature` unless the same one is kept already. */
    fun save(signature: Json, now: Long) {
        val text = signature.stringify()
        if (list().any { it.signature.stringify() == text }) return
        dir.mkdirs()
        File(dir, "%013d.json".format(now)).writeText(text)
    }

    fun delete(id: String) {
        File(dir, "$id.json").delete()
    }
}

/**
 * The Sign tool (M12): a signature is drawn on the pad or picked as an image, then a tap puts it in the signature
 * field under the finger or on the page there. A placed signature is selected by a tap, moved by a drag, resized by
 * its corner and deleted; each change is one placeSignature (or removeSignature) op.
 */
class SignatureTool(private val app: AppState, private val editor: EditorState) {
    /** The signature to place: Json.obj("ink" to …) or Json.obj("image" to …), with its width / height. */
    var chosen by mutableStateOf<Json.Obj?>(null)
        private set
    var aspect = PAD_WIDTH / PAD_HEIGHT
        private set
    /** Strokes on the pad, in pad units: x0, y0, x1, y1, … */
    val strokes = mutableStateListOf<List<Double>>()
    var selected by mutableStateOf<String?>(null)
        private set
    var confirmFlatten by mutableStateOf(false)
    /** Picked images have their paper made transparent (core's whiteToAlpha); the chosen image follows the switch. */
    var whiteToTransparent by mutableStateOf(true)
        private set

    fun switchWhiteToTransparent(on: Boolean) {
        whiteToTransparent = on
        val image = chosen?.obj?.get("image")?.obj ?: return
        chosen = Json.obj("image" to imageJson(image.getValue("format").str, image.getValue("data").str))
    }

    private fun imageJson(format: String, data: String) =
        Json.obj("format" to Json.Str(format), "data" to Json.Str(data), "whiteToTransparent" to if (whiteToTransparent) Json.Bool(true) else null)

    private fun round1(v: Double) = (v * 10).roundToInt() / 10.0

    fun inkJson(): Json = Json.obj(
        "width" to Json.Num(PAD_WIDTH), "height" to Json.Num(PAD_HEIGHT), "lineWidth" to Json.Num(INK_WIDTH),
        "color" to Json.Arr(INK_COLOR.map { Json.Num(it) }),
        "strokes" to Json.Arr(strokes.map { s -> Json.Arr(s.map { Json.Num(round1(it)) }) }),
    )

    /** The pad's strokes become the signature to place, and are kept for next time. */
    fun useInk() {
        if (strokes.isEmpty()) return
        val sig = Json.obj("ink" to inkJson())
        use(sig)
        app.saveSignature(sig)
        strokes.clear()
    }

    /** A picked PNG or GIF (its transparency kept) or JPEG, its paper taken out when the switch is on, becomes the signature to place, and is kept for next time. */
    fun useImage(bytes: ByteArray, format: String) {
        if (signatureImageSize(format, bytes) == null) {
            editor.message = Res.string.signature_unreadable
            return
        }
        val sig = Json.obj("image" to imageJson(format, Base64.getEncoder().encodeToString(bytes)))
        use(sig)
        app.saveSignature(sig)
        editor.sheet = Sheet.NONE
    }

    fun use(signature: Json.Obj) {
        val ink = signature.obj["ink"]?.obj
        val image = signature.obj["image"]?.obj
        aspect = when {
            ink != null -> ink.getValue("width").num / ink.getValue("height").num
            image != null -> signatureImageSize(image.getValue("format").str, Base64.getDecoder().decode(image.getValue("data").str))!!.let { (w, h) -> w.toDouble() / h }
            else -> return
        }
        chosen = signature
        editor.message = Res.string.signature_place_hint
    }

    fun clearPad() = strokes.clear()

    fun select(id: String?) {
        selected = id
    }

    private fun nextId(): String {
        val used = app.history.ops.mapNotNull { (it.obj["id"] as? Json.Str)?.value?.removePrefix("sig-")?.toIntOrNull() }
        return "sig-" + ((used.maxOrNull() ?: 0) + 1)
    }

    private fun op(id: String, place: Array<Pair<String, Json>>, signature: Json.Obj) =
        Json.obj("type" to Json.Str("placeSignature"), "id" to Json.Str(id), *place, *signature.obj.entries.map { it.key to it.value }.toTypedArray())

    private fun rectJson(r: Rect) = Json.obj("x0" to Json.Num(round1(r.x0)), "y0" to Json.Num(round1(r.y0)), "x1" to Json.Num(round1(r.x1)), "y1" to Json.Num(round1(r.y1)))

    /** A tap with the Sign tool: into the signature field under it, else on the page centred there. */
    fun tap(v: ViewerState, x: Double, y: Double) {
        selected = null
        val p = v.toPage(x, y) ?: return
        val signature = chosen ?: run {
            editor.sheet = Sheet.SIGN
            return
        }
        val field = app.signatureFields.firstOrNull { f -> f.pageIndex == p.pageIndex && p.x >= f.rect[0] && p.x <= f.rect[2] && p.y >= f.rect[1] && p.y <= f.rect[3] }
        if (field != null) {
            app.edit(op(nextId(), arrayOf("field" to Json.Str(field.name)), signature))
            return
        }
        val w = PLACED_WIDTH
        val h = w / aspect
        val id = nextId()
        app.edit(op(id, arrayOf("pageIndex" to Json.Num(p.pageIndex.toDouble()), "rect" to rectJson(Rect(p.x - w / 2, p.y - h / 2, p.x + w / 2, p.y + h / 2))), signature))
        selected = id
    }

    /** The placed signature `id` at a new rect: the same op with the rect replaced. */
    fun moveTo(id: String, r: Rect) {
        val placed = placedSignatures(app.history.ops).firstOrNull { it.id == id } ?: return
        if (r == placed.rect) return
        app.edit(Json.Obj(LinkedHashMap(placed.op.obj + ("rect" to rectJson(r)))))
    }

    fun delete(id: String? = selected) {
        if (id == null) return
        app.edit(Json.obj("type" to Json.Str("removeSignature"), "id" to Json.Str(id)))
        if (selected == id) selected = null
    }

    fun flatten() {
        confirmFlatten = false
        selected = null
        app.edit(Json.obj("type" to Json.Str("flattenForm")))
    }
}

private fun DrawScope.drawInk(ink: Json, color: Color = Color(0xFF1A3380)) {
    val o = ink.obj
    val sx = size.width / o.getValue("width").num.toFloat()
    val sy = size.height / o.getValue("height").num.toFloat()
    val line = (o.getValue("lineWidth").num.toFloat() * minOf(sx, sy)).coerceAtLeast(1f)
    for (s in o.getValue("strokes").arr) {
        val pts = s.arr.map { it.num.toFloat() }
        if (pts.size == 2) drawCircle(color, line / 2, Offset(pts[0] * sx, pts[1] * sy))
        for (i in 2 until pts.size step 2) drawLine(color, Offset(pts[i - 2] * sx, pts[i - 1] * sy), Offset(pts[i] * sx, pts[i + 1] * sy), line, StrokeCap.Round)
    }
}

/** What a signature looks like, for the saved list and the chosen one: ink drawn, an image decoded. */
@Composable
private fun SignaturePreview(signature: Json, modifier: Modifier) {
    val ink = signature.obj["ink"]
    val image = signature.obj["image"]
    val bitmap = remember(image) {
        image?.obj?.getValue("data")?.str?.let { d -> Base64.getDecoder().decode(d).let { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size) } }
    }
    Box(modifier.background(Color.White, RoundedCornerShape(4.dp)).border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(4.dp))) {
        if (ink != null) Canvas(Modifier.fillMaxSize().padding(4.dp)) { drawInk(ink) }
        else if (bitmap != null) androidx.compose.foundation.Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize().padding(4.dp))
    }
}

/** The Sign sheet: the pad with Clear, Use and Keep, Pick image, and the kept signatures. */
@Composable
fun SignSheet(app: AppState, editor: EditorState) {
    val s = editor.signing
    val padLabel = stringResource(Res.string.signature_pad)
    Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        var current by remember { mutableStateOf<List<Double>?>(null) }
        Canvas(
            Modifier.fillMaxWidth().aspectRatio((PAD_WIDTH / PAD_HEIGHT).toFloat()).background(Color.White, RoundedCornerShape(4.dp))
                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(4.dp)).testTag("signature-pad")
                .semantics { contentDescription = padLabel }
                .pointerInput(Unit) {
                    fun pad(o: Offset) = listOf(o.x / size.width * PAD_WIDTH, o.y / size.height * PAD_HEIGHT)
                    detectDragGestures(
                        onDragStart = { current = pad(it) },
                        onDrag = { change, _ -> current = current.orEmpty() + pad(change.position) },
                        onDragEnd = { current?.let { s.strokes.add(it) }; current = null },
                        onDragCancel = { current = null },
                    )
                }
                .pointerInput(Unit) { detectTapGestures { s.strokes.add(pad(it, size.width, size.height)) } },
        ) {
            drawLine(Color.LightGray, Offset(size.width * 0.05f, size.height * 0.8f), Offset(size.width * 0.95f, size.height * 0.8f), 1f)
            val all = s.strokes + listOfNotNull(current)
            drawInk(Json.obj(
                "width" to Json.Num(PAD_WIDTH), "height" to Json.Num(PAD_HEIGHT), "lineWidth" to Json.Num(INK_WIDTH),
                "strokes" to Json.Arr(all.map { st -> Json.Arr(st.map { Json.Num(it) }) }),
            ))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = s::clearPad, enabled = s.strokes.isNotEmpty(), modifier = Modifier.heightIn(min = 48.dp).testTag("signature-clear")) { Text(stringResource(Res.string.signature_clear)) }
            TextButton(onClick = { s.useInk(); editor.sheet = Sheet.NONE }, enabled = s.strokes.isNotEmpty(), modifier = Modifier.heightIn(min = 48.dp).testTag("signature-use")) { Text(stringResource(Res.string.signature_use)) }
        }
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            TextButton(onClick = app::requestSignatureImage, modifier = Modifier.heightIn(min = 48.dp).testTag("signature-pick")) { Text(stringResource(Res.string.signature_pick)) }
            Row(
                Modifier.heightIn(min = 48.dp).toggleable(s.whiteToTransparent, role = androidx.compose.ui.semantics.Role.Switch, onValueChange = s::switchWhiteToTransparent)
                    .padding(horizontal = 8.dp).testTag("signature-white"),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                androidx.compose.material3.Switch(checked = s.whiteToTransparent, onCheckedChange = null)
                Text(stringResource(Res.string.signature_white), Modifier.padding(start = 8.dp))
            }
        }
        if (app.savedSignatures.isNotEmpty()) {
            Text(stringResource(Res.string.signature_kept), style = MaterialTheme.typography.labelLarge)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(app.savedSignatures, key = { it.id }) { saved ->
                    val label = stringResource(Res.string.signature_kept_item)
                    Box {
                        SignaturePreview(
                            saved.signature,
                            Modifier.width(144.dp).aspectRatio(3f).clickable { s.use(saved.signature as Json.Obj); editor.sheet = Sheet.NONE }
                                .semantics { contentDescription = label }.testTag("signature-saved:${saved.id}"),
                        )
                        IconButton(onClick = { app.deleteSavedSignature(saved.id) }, modifier = Modifier.offset(108.dp, (-8).dp).testTag("signature-forget:${saved.id}")) {
                            Icon(Icons.Default.Close, stringResource(Res.string.signature_forget))
                        }
                    }
                }
            }
        }
    }
}

private fun pad(o: Offset, w: Int, h: Int) = listOf(o.x / w * PAD_WIDTH, o.y / h * PAD_HEIGHT)

/**
 * Signature fields (dashed, "Sign here" while the Sign tool is on) and the signatures placed on the visible pages:
 * a tap selects one, a drag moves it, its corner handle resizes it.
 */
@Composable
fun SignaturesOverlay(app: AppState, editor: EditorState, state: ViewerState) {
    val s = editor.signing
    val visible = state.layout.visiblePages(state.scrollY).toSet()
    val signing = editor.tool == Tool.SIGN
    if (signing && app.signatureFields.isNotEmpty()) {
        Canvas(Modifier.fillMaxSize().testTag("signature-fields")) {
            for (f in app.signatureFields) {
                if (f.pageIndex !in visible) continue
                val r = viewportRect(state, f.pageIndex, Rect(f.rect[0], f.rect[1], f.rect[2], f.rect[3]))
                drawRect(SignatureAccent.copy(alpha = 0.08f), r.topLeft, r.size)
                drawRect(SignatureAccent, r.topLeft, r.size, style = Stroke(2f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 5f))))
            }
        }
    }
    val density = LocalDensity.current
    for (placed in placedSignatures(app.history.ops)) {
        if (placed.pageIndex !in visible) continue
        val r = viewportRect(state, placed.pageIndex, placed.rect)
        val isSelected = s.selected == placed.id
        var drag by remember(placed.id, placed.rect) { mutableStateOf(Offset.Zero) }
        var grow by remember(placed.id, placed.rect) { mutableStateOf(Offset.Zero) }
        val label = stringResource(Res.string.signature_placed)
        with(density) {
            // The box takes at least 48 dp for touch; the outline is the signature's own rect.
            val minPx = 48.dp.toPx()
            val bw = maxOf(r.width + grow.x, minPx)
            val bh = maxOf(r.height + grow.y, minPx)
            Box(
                Modifier.offset { IntOffset((r.left + drag.x).roundToInt(), (r.top + drag.y).roundToInt()) }
                    .size(bw.toDp(), bh.toDp())
                    .border(if (isSelected) 2.dp else 1.dp, SignatureAccent.copy(alpha = if (isSelected) 1f else 0.5f))
                    .semantics { contentDescription = label }
                    .testTag("signature:${placed.id}")
                    .pointerInput(placed.id, placed.rect) {
                        detectTapGestures { s.select(placed.id) }
                    }
                    .pointerInput(placed.id, placed.rect) {
                        detectDragGestures(
                            onDragStart = { s.select(placed.id) },
                            onDrag = { change, amount -> change.consume(); drag += amount },
                            onDragEnd = { s.moveTo(placed.id, movedRect(state, placed.pageIndex, placed.rect, r, drag, Offset.Zero)) },
                            onDragCancel = { drag = Offset.Zero },
                        )
                    },
            ) {
                if (isSelected) {
                    Box(
                        Modifier.offset { IntOffset((bw - 48.dp.toPx()).roundToInt(), (bh - 48.dp.toPx()).roundToInt()) }.size(48.dp)
                            .semantics { contentDescription = "" }
                            .testTag("signature-resize:${placed.id}")
                            .pointerInput(placed.id, placed.rect) {
                                detectDragGestures(
                                    onDrag = { change, amount -> change.consume(); grow += amount },
                                    onDragEnd = { s.moveTo(placed.id, movedRect(state, placed.pageIndex, placed.rect, r, Offset.Zero, grow)) },
                                    onDragCancel = { grow = Offset.Zero },
                                )
                            },
                    ) { Box(Modifier.offset(36.dp, 36.dp).size(12.dp).background(SignatureAccent)) }
                }
            }
            if (isSelected) {
                Surface(
                    Modifier.offset { IntOffset((r.left + drag.x).roundToInt(), (r.top + drag.y - 52.dp.toPx()).roundToInt()) },
                    shape = RoundedCornerShape(8.dp), tonalElevation = 4.dp, shadowElevation = 4.dp,
                ) {
                    IconButton(onClick = { s.delete(placed.id) }, modifier = Modifier.testTag("signature-delete")) { Icon(Icons.Default.Delete, stringResource(Res.string.delete)) }
                }
            }
        }
    }
    if (s.confirmFlatten) {
        AlertDialog(
            onDismissRequest = { s.confirmFlatten = false },
            modifier = Modifier.testTag("flatten-dialog"),
            title = { Text(stringResource(Res.string.flatten_form)) },
            text = { Text(stringResource(Res.string.flatten_explain)) },
            confirmButton = { TextButton(onClick = s::flatten, modifier = Modifier.testTag("flatten-confirm")) { Text(stringResource(Res.string.flatten)) } },
            dismissButton = { TextButton(onClick = { s.confirmFlatten = false }) { Text(stringResource(Res.string.cancel)) } },
        )
    }
}

private fun viewportRect(state: ViewerState, pageIndex: Int, r: Rect): androidx.compose.ui.geometry.Rect {
    val a = state.toViewport(pageIndex, r.x0, r.y0)
    val b = state.toViewport(pageIndex, r.x1, r.y1)
    return androidx.compose.ui.geometry.Rect(minOf(a[0], b[0]).toFloat(), minOf(a[1], b[1]).toFloat(), maxOf(a[0], b[0]).toFloat(), maxOf(a[1], b[1]).toFloat())
}

/**
 * The page rect after the viewport box `r` was dragged by `move` and its bottom-right corner by `grow` (pixels): its
 * two corners mapped back to the page, so any rotation and zoom work. The corner can't cross the opposite one.
 */
private fun movedRect(state: ViewerState, pageIndex: Int, page: Rect, r: androidx.compose.ui.geometry.Rect, move: Offset, grow: Offset): Rect {
    val tl = state.toPage((r.left + move.x).toDouble(), (r.top + move.y).toDouble(), pageIndex) ?: return page
    val br = state.toPage((r.right + move.x + grow.x).coerceAtLeast(r.left + 8f).toDouble(), (r.bottom + move.y + grow.y).coerceAtLeast(r.top + 8f).toDouble(), pageIndex) ?: return page
    return Rect(minOf(tl.x, br.x), minOf(tl.y, br.y), maxOf(tl.x, br.x), maxOf(tl.y, br.y))
}
