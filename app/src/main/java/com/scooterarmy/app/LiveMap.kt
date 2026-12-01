package com.scooterarmy.app

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Overlay
import org.osmdroid.views.overlay.Polyline
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Bottom-pill status text for the live map (pure, harness-tested).
 * "Auto-stop" is the app's real idle auto-stop setting (Settings → idle
 * minutes, 0 = off) — the pill never claims it is off when it is on.
 */
fun liveStatusText(recording: Boolean, idleMin: Int): String {
    if (!recording) return "Not recording"
    return if (idleMin > 0) "Recording ride • Auto-stop $idleMin min"
    else "Recording ride • Auto-stop off"
}

/**
 * Live map page (look-pro) — swipe-right from the speedometer, swipe back
 * (or tap ‹) to return. Draws the current ride's route LIVE in blue as
 * the fixes come in, reusing the ride's recorded route points — no second
 * recording pipeline. The camera FOLLOWS the rider while a ride is
 * recording (Build #95): on each new usable fix the map centres on the
 * rider — "it should snap to location". A manual pan pauses following
 * (follow-until-pan): the map stays where the user put it until the
 * home button tap, which recentres AND resumes following while
 * recording. When NOT recording the camera moves exactly once per
 * open (Build #97: the map centres on the last real fix when it
 * becomes visible, or on the first usable fix after open if none
 * exists yet) and NEVER again on its own (Build #94 rule, kept):
 * scrolling, panning, and later fixes move nothing unless the home
 * button is tapped. The position dot and the route line still update
 * live on every fix, so the rider's progress is always visible.
 * When not recording it shows just the current position, no trail, no
 * LIVE badge, no End pin. Build #104: the End pin is gone entirely —
 * the route (and both pins) clear off the map the moment the ride
 * stops; the saved route lives in View Route, not here.
 *
 * Touch note (Build #85): the page is a direct child of rootLayout, NOT
 * a ViewPager2 page any more (the pager is gone since Build #81) — the
 * swipe-back is MainActivity.dispatchTouchEvent (fling detector +
 * drag-release tracking), so a horizontal drag on the map switches
 * pages, same as the pager did. Pinch-zoom and panning work on the map
 * itself, and multi-touch never triggers a page switch.
 */
class LiveMap(
    root: View,
    private val onBack: () -> Unit,
    private val idleMin: () -> Int
) {
    private val map: MapView = root.findViewById(R.id.liveMap)
    // Build #91: the chrome is OPTIONAL — the swipe page has the full
    // chips row + badge + pill + back/zoom/home buttons, but the
    // landscape embed (a second LiveMap bound to the landPanel column)
    // has only the map + badge + pill. Nullable everywhere, guarded
    // everywhere: a missing chip/button is skipped, never a crash.
    // The map, route line, labels overlay and position dot are NOT
    // optional — they are the live map itself.
    private val speedVal: TextView? = root.findViewById(R.id.liveSpeedVal)
    private val distVal: TextView? = root.findViewById(R.id.liveDistVal)
    private val timeVal: TextView? = root.findViewById(R.id.liveTimeVal)
    private val liveBadge: TextView? = root.findViewById(R.id.liveBadge)
    private val statusPill: TextView? = root.findViewById(R.id.liveStatusPill)
    // Chip containers (Build #86 ids in page_live_map.xml) — their
    // backgrounds are set in code below, same recipe as the main screen.
    private val speedChip: View? = root.findViewById(R.id.liveSpeedChip)
    private val distChip: View? = root.findViewById(R.id.liveDistChip)
    private val timeChip: View? = root.findViewById(R.id.liveTimeChip)

    private val density = map.context.resources.displayMetrics.density
    // Build #102: thicker CASED route line in Path mode (same fix as
    // the route dialog — Dec 1 truck test: parts of the 4dp line went
    // missing at the wide fit view). Dark casing (11dp) under the blue
    // line (7dp), both one continuous Path (usePath=true).
    private val routeLineCasing = Polyline(map, true).apply {
        color = Color.parseColor("#07172f")
        width = 11f * density
    }
    private val routeLine = Polyline(map, true).apply {
        color = Color.parseColor("#00b4ff")
        width = 7f * density
    }
    private val positionOverlay = PositionOverlay()
    private var startMarker: Marker? = null
    private var endMarker: Marker? = null
    /** Speed-alert flash (Build #102): while the alert is over, the
     * speed number flashes RED (same 500ms alpha pulse as the main
     * banner). The animator is the running state — null means the
     * number is normal white. Cancelled in onHidden() and
     * onDestroy(), so a red flashing number can never survive
     * leaving the page or a rotation. */
    private var speedAlertAnimator: android.animation.ObjectAnimator? = null
    /** Build #102: true while this map instance is visible (set in
     * onShown, cleared in onHidden). Fixes keep arriving while the
     * page is hidden, and a hidden flash must never start — onFix
     * only flashes when visible (speedAlertFlashNext). */
    private var mapVisible = false
    private var lastRouteSize = -1
    private var recording = false
    /** Camera follow state (Build #95): FOLLOWING while a ride is
     * recording and the user has not panned away, PAUSED after a
     * manual pan (resumed by the home tap while recording), OFF
     * otherwise. Transitions live in Models.kt (pure, harness-tested);
     * this field is the instance's current state — each LiveMap
     * (swipe page + landscape embed) tracks its own, so panning one
     * never pauses the other. */
    private var followMode: MapFollow = MapFollow.OFF
    /** Manual-pan tracking for follow-until-pan (Build #95): the
     * touch-down point and live pointer count. A single-pointer drag
     * past the touch slop (8dp) pauses following; taps and
     * multi-touch (pinch-zoom) never do. */
    private var panDownX = 0f
    private var panDownY = 0f
    private var panPointers = 0
    private var panMoved = false
    /** Last known real GPS fix, for the home / reposition button
     * (Build #88). Set on every fix, recording or not. Never a
     * fallback — if no fix has arrived yet, the button does nothing. */
    private var lastFix: GeoPoint? = null
    /** Center-on-open wait (Build #97): true when the map page
     * became visible with no fix yet, so the first usable fix after
     * open centers it once. A manual pan before any fix clears it
     * (the #94 rule wins); hiding the page clears it too. Each
     * LiveMap (swipe page + landscape embed) tracks its own. */
    private var pendingOpenCenter = false

    init {
        // Build #86: code-built brushed-steel backgrounds with zero
        // minimum size (Backgrounds.kt) — the old chip_pill /
        // chip_pill_amber / status_pill_bg XMLs each floored their chip
        // at 1000px tall (the Build #79 bitmap-floor defect), so the
        // chips row and the pill were giant steel boxes squeezing the
        // MapView into thin strips (Casey's Build #85 screenshot).
        // Speed chip keeps the LED-orange border (CHIP_AMBER); the
        // distance/time chips take the steel-blue secondary accent
        // (CHIP_PLAIN), echoing the map's blue route line.
        val res = map.context.resources
        speedChip?.background = brushedPanelBackground(res, PanelVariant.CHIP_BLUE)
        distChip?.background = brushedPanelBackground(res, PanelVariant.CHIP_PLAIN)
        timeChip?.background = brushedPanelBackground(res, PanelVariant.CHIP_PLAIN)
        statusPill?.background = brushedPanelBackground(res, PanelVariant.PILL)
        map.setTileSource(EsriDarkTiles.source())
        // Navy + zoom cap (Build #86: map max 18, source max 16) —
        // after setTileSource, so the tiles overlay exists for the tint.
        // Same single call the route dialog uses; same matrix, same cap.
        EsriDarkTiles.applyNavy(map)
        map.setMultiTouchControls(true)
        // Build #88: hide osmdroid's built-in +/− zoom buttons — they
        // sit bottom-center, exactly where the status pill is, so on
        // Casey's phone (screenshot 6721, recording) only two white
        // slivers showed above the pill. Custom +/− buttons (same
        // style as the home button, right side above the pill) call
        // the same controller.zoomIn()/zoomOut() — no zoom change.
        map.setBuiltInZoomControls(false)
        map.setUseDataConnection(true)
        // Build #85: a home fallback centre (Glasgow, KY — Casey's town),
        // so the map shows familiar tiles on the first swipe even before
        // the first GPS fix arrives. Without it the map opens at (0, 0)
        // — ocean off Africa at zoom 16 — which reads as a blank/broken
        // page. Build #94: the map opens at zoom 15, not 16 — the
        // reference frame Casey sent is a zoomed-out highway view, and
        // the transportation labels are ~3x denser per screen at z15
        // (15.7% vs 5.0% non-transparent tile area over downtown
        // Glasgow), so more highway shields + street names are visible
        // at a glance. Still street-level, still real tiles at every
        // zoom the map allows, pinch-in to 18 unchanged.
        map.controller.setCenter(GeoPoint(37.006, -85.921))
        map.controller.setZoom(15.0)
        // Build #103: labels overlay BEFORE the route — same reason
        // as the route dialog: the reference layer's white road
        // stroke was striping the blue route on device. Under the
        // route it is hidden; the position dot and pins stay on top.
        EsriDarkTiles.addLabelsOverlay(map)
        map.overlays.add(routeLineCasing)
        map.overlays.add(routeLine)
        map.overlays.add(positionOverlay)
        // Build #95: follow-until-pan — a manual single-pointer drag
        // past the touch slop pauses following (Models.followOnPan).
        // The listener returns false, so the MapView still handles the
        // touch itself (pan/zoom work exactly as before); this only
        // watches. Multi-touch (pinch-zoom) never pauses following,
        // and programmatic recentering never generates touch events,
        // so it can never pause itself. Note: a swipe that switches
        // pages starts as a drag on the map, so leaving the page also
        // pauses following — the home tap resumes it on return.
        val panSlopPx = 8f * density
        map.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    panDownX = ev.x
                    panDownY = ev.y
                    panPointers = 1
                    panMoved = false
                }
                MotionEvent.ACTION_POINTER_DOWN -> panPointers++
                MotionEvent.ACTION_POINTER_UP -> if (panPointers > 0) panPointers--
                MotionEvent.ACTION_MOVE -> {
                    if (panPointers == 1 && !panMoved &&
                        panExceedsSlop(ev.x - panDownX, ev.y - panDownY, panSlopPx)
                    ) {
                        panMoved = true
                        followMode = followOnPan(followMode)
                        // Build #97: a manual pan before any fix
                        // cancels the pending open-center — the user
                        // took the map somewhere on purpose, so the
                        // #94 rule wins and the later fix must NOT
                        // pull it back.
                        pendingOpenCenter = openCenterOnPan(pendingOpenCenter)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> panPointers = 0
            }
            false
        }
        root.findViewById<View>(R.id.liveMapBack)?.setOnClickListener { onBack() }
        // Build #88: home / reposition button — centres the map on the
        // last known fix at the current zoom. No fix yet = no-op.
        root.findViewById<View>(R.id.liveHomeBtn)?.setOnClickListener { recenter() }
        // Build #88: custom zoom buttons (built-ins hidden above) —
        // same one-level steps the built-in buttons did, so the map's
        // min/max zoom still apply; behaviour unchanged.
        root.findViewById<View>(R.id.liveZoomInBtn)?.setOnClickListener { map.controller.zoomIn() }
        root.findViewById<View>(R.id.liveZoomOutBtn)?.setOnClickListener { map.controller.zoomOut() }
        setRecording(false)
    }

    /** Home button: re-centre on the last known real fix at the current
     * zoom. Real location only — never the Glasgow fallback, never a
     * fake. No fix yet: nothing happens. Build #95: the tap ALSO
     * resumes following, but only if a ride is still recording — when
     * not recording it centres once and following stays OFF, so the
     * next fix does NOT move the map (the Build #94 rule, kept). */
    fun recenter() {
        val fix = lastFix ?: return
        map.controller.setCenter(fix)
        followMode = followOnHome(followMode, recording)
        map.invalidate()
    }

    /** Build #97 — the map page just became visible (swipe-right to
     * it, or the landscape embed just appeared on rotation). Center
     * ONCE on the last real fix if one exists — Casey: "when maps
     * open it should auto center to my location". No fix yet: wait
     * for the first usable fix after open (pendingOpenCenter) —
     * unless the user pans first, then the #94 rule wins and no
     * centering happens. If a ride is still recording and following
     * was paused (a pan, or the #95 swipe-away caveat where leaving
     * the page pauses it), reopening ALSO resumes following from the
     * centered position. Never the Glasgow fallback, never a fake.
     * After this one center the normal rules resume immediately:
     * recording → follow-until-pan (#95), idle → nothing moves on
     * its own (#94). */
    fun onShown() {
        mapVisible = true
        val fix = lastFix
        if (fix != null) {
            pendingOpenCenter = false
            map.controller.setCenter(fix)
            followMode = openCenterResumeFollow(recording, followMode)
            map.invalidate()
        } else {
            pendingOpenCenter = openCenterPendingAfterShow(false)
        }
    }

    /** Build #97 — the map page just became hidden (swipe back to
     * the speedo, or the landscape embed just disappeared). A
     * pending first-fix center is dropped: a fix that arrives while
     * the map is hidden must not center it behind the user's back —
     * the next open centers on the last fix anyway. Build #102: the
     * speed-alert flash stops too — a red flashing number must never
     * survive leaving the page. */
    fun onHidden() {
        mapVisible = false
        pendingOpenCenter = false
        setSpeedAlertOver(false)
    }

    fun onResume() = map.onResume()
    fun onPause() = map.onPause()

    /**
     * Re-request tiles + redraw, called when the live-map page is swiped
     * into view (Build #78, still true after the pager is gone: the map
     * is created while GONE and its first draw happens only when it
     * becomes visible). A forced redraw here makes sure tiles are
     * actually requested then, instead of leaving the "Map data not yet
     * available" placeholders on screen. Cheap — a no-op redraw when
     * tiles are already there.
     * (TilesOverlay has no invalidate() of its own — MapView.invalidate()
     * drives the overlay draw that requests missing tiles.)
     */
    fun refresh() {
        map.invalidate()
    }
    fun onDestroy() {
        setSpeedAlertOver(false)
        map.onDetach()
    }

    /**
     * Build #102 — mirror the speed alert on the live-map speed
     * number. `over` is MainActivity's latched verdict from
     * checkSpeedAlert (same state as the banner and the beep — no
     * second threshold is computed here). The flash itself follows
     * speedAlertFlashNext: it runs only while over AND this map is
     * visible, so a fix (or a limit change) arriving while hidden
     * can never start a flash behind the user's back. While
     * flashing, the number turns red and pulses (500ms alpha
     * 1↔0.55, same as the banner); back under, the white color and
     * alpha 1 are restored and the animator is cancelled.
     * Idempotent: called on every fix and from checkSpeedAlert, it
     * only starts the animator on the rising edge and only restores
     * on the falling edge. No beep — the banner owns that.
     */
    fun setSpeedAlertOver(over: Boolean) {
        val num = speedVal ?: return
        if (speedAlertFlashNext(over, !mapVisible)) {
            if (speedAlertAnimator == null) {
                num.setTextColor(Color.parseColor("#ff2d1a"))
                speedAlertAnimator =
                    android.animation.ObjectAnimator.ofFloat(num, "alpha", 1f, 0.55f).apply {
                        duration = 500
                        repeatMode = android.animation.ValueAnimator.REVERSE
                        repeatCount = android.animation.ValueAnimator.INFINITE
                        start()
                    }
            }
        } else {
            speedAlertAnimator?.cancel()
            speedAlertAnimator = null
            num.setTextColor(Color.WHITE)
            num.alpha = 1f
        }
    }

    /** Called on every GPS fix from MainActivity.handleFix. `usable`
     * is handleFix's own verdict (Doppler speed present, accuracy
     * within ACC_REJECT, no speed-accuracy rejection, no spike) —
     * passed in so the camera never chases a bad fix. `speedAlertOver`
     * is MainActivity's latched alert verdict for THIS fix
     * (checkSpeedAlert already ran in updateSpeedDisplay, earlier
     * in the same fix) — the map flashes the speed number red while
     * over, same state as the banner and the beep. */
    fun onFix(
        f: FixData,
        recording: Boolean,
        speedMph: Double,
        distMi: Double,
        rideSeconds: Int,
        route: List<RoutePoint>,
        usable: Boolean,
        speedAlertOver: Boolean
    ) {
        speedVal?.text = "${speedMph.roundToInt()} mph"
        // Build #102: mirror the speed alert on the number
        // (setSpeedAlertOver enforces the visible-only rule).
        setSpeedAlertOver(speedAlertOver)
        distVal?.text = String.format(Locale.US, "%.1f mi", distMi)
        timeVal?.text = fmtDur(rideSeconds)
        val pos = GeoPoint(f.lat, f.lon)
        lastFix = pos
        // Build #97: center once on open — if the map opened with no
        // fix yet (pendingOpenCenter), the first USABLE fix after
        // open centers it once. A bad fix does NOT consume the
        // pending center (the next usable fix still centers). If a
        // ride is still recording, centering here ALSO resumes
        // following (reopening resolves the #95 swipe-away caveat).
        if (openCenterConsumedByFix(pendingOpenCenter, usable)) {
            pendingOpenCenter = false
            map.controller.setCenter(pos)
            followMode = openCenterResumeFollow(recording, followMode)
        }
        // Heading arrow only while actually moving — a stopped chip can
        // keep reporting its last bearing, which would point a lie.
        positionOverlay.setPosition(pos, if (speedMph >= 1.0) f.bearingDeg else null)
        if (recording && route.size != lastRouteSize) {
            lastRouteSize = route.size
            routeLineCasing.setPoints(route.map { GeoPoint(it.lat, it.lon) })
            routeLine.setPoints(route.map { GeoPoint(it.lat, it.lon) })
            if (startMarker == null && route.isNotEmpty()) {
                val first = route.first()
                startMarker = RouteMapDialog.pinMarker(
                    map, GeoPoint(first.lat, first.lon),
                    Color.parseColor("#39ff14"), "Start"
                ).also { map.overlays.add(it) }
            }
        }
        // Build #95: follow-while-recording — on each new usable fix
        // the camera snaps to the rider, but ONLY while recording AND
        // following (a manual pan pauses it until the home tap) AND
        // the fix is usable. Build #97: opening the map centres it
        // ONCE (onShown, or the pending branch above) — after that
        // one center, when not recording the camera NEVER moves on
        // its own again (Build #94 rule, kept): the #94 complaint was
        // the map snapping back repeatedly while scrolling, and that
        // stays fixed — fixes and pans after open move nothing unless
        // the home button is tapped. The position dot, the route line
        // and the chips still update live on every fix — only the
        // camera is gated.
        if (followShouldCenterOnFix(followMode, recording, usable)) {
            map.controller.setCenter(pos)
        }
        map.invalidate()
    }

    /** Once a second while a ride runs (live tick) — keeps ride time fresh
     *  even between GPS fixes. */
    fun tick(rideSeconds: Int) {
        timeVal?.text = fmtDur(rideSeconds)
    }

    fun onSessionStart() {
        recording = true
        startMarker?.let { map.overlays.remove(it) }
        endMarker?.let { map.overlays.remove(it) }
        startMarker = null
        endMarker = null
        lastRouteSize = -1
        routeLineCasing.setPoints(emptyList())
        routeLine.setPoints(emptyList())
        // Build #95: a new ride starts following immediately — and
        // snaps to the rider at once on the last real fix (never the
        // Glasgow fallback), so the map is already on the rider
        // before the next fix arrives ~1s later.
        followMode = followOnSessionStart()
        lastFix?.let { map.controller.setCenter(it) }
        setRecording(true)
        map.invalidate()
    }

    fun onSessionStop() {
        recording = false
        // Build #95: following ends with the ride — the camera never
        // moves on its own again until the next ride starts.
        followMode = followOnSessionStop()
        // Build #104: the finished route clears off the live map when
        // the ride stops — the trace must not linger after STOP. Both
        // polylines are emptied and BOTH markers come off, so no lone
        // red End pin (and no green Start pin) floats on an empty map
        // with no route. The End marker is no longer added at stop.
        // The saved route still shows in View Route — that is the log
        // dialog, untouched — and the rider position dot stays.
        startMarker?.let { map.overlays.remove(it) }
        endMarker?.let { map.overlays.remove(it) }
        startMarker = null
        endMarker = null
        lastRouteSize = -1
        routeLineCasing.setPoints(emptyList())
        routeLine.setPoints(emptyList())
        // Build #101: STOP resets the RIDE TIME chip to 0:00 at once —
        // the chip must ONLY count while a ride is started. MainActivity
        // clears the session start too, so the next onFix writes 0:00
        // and it stays frozen while idle; this line covers the gap
        // before the next GPS fix (and the no-fix case, e.g. indoors).
        // Same class serves the swipe page and the landscape embed, so
        // one change covers both.
        timeVal?.text = fmtDur(0)
        setRecording(false)
        map.invalidate()
    }

    private fun setRecording(isRecording: Boolean) {
        recording = isRecording
        liveBadge?.visibility = if (isRecording) View.VISIBLE else View.GONE
        statusPill?.text = liveStatusText(isRecording, idleMin())
    }

    /** Glowing current-position dot + heading arrow, drawn over the map. */
    private inner class PositionOverlay : Overlay() {
        private var pos: GeoPoint? = null
        private var bearing: Float? = null

        fun setPosition(p: GeoPoint, b: Float?) {
            pos = p
            bearing = b
        }

        override fun draw(canvas: Canvas, mapView: MapView, shadow: Boolean) {
            if (shadow) return
            val p = pos ?: return
            val pt = mapView.projection.toPixels(p, null) ?: return
            val x = pt.x.toFloat()
            val y = pt.y.toFloat()
            // Soft blue glow.
            val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#4000b4ff"); style = Paint.Style.FILL
            }
            canvas.drawCircle(x, y, 26f * density, glow)
            // White dot with a blue ring.
            val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#00b4ff"); style = Paint.Style.FILL
            }
            canvas.drawCircle(x, y, 9f * density, ring)
            val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE; style = Paint.Style.FILL
            }
            canvas.drawCircle(x, y, 5.5f * density, dot)
            // Heading arrow — points along the bearing (0° = up/north).
            val b = bearing ?: return
            val arrow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE; style = Paint.Style.FILL
            }
            val tri = Path().apply {
                moveTo(0f, -26f * density)
                lineTo(8f * density, -8f * density)
                lineTo(-8f * density, -8f * density)
                close()
            }
            canvas.save()
            canvas.translate(x, y)
            canvas.rotate(b)
            canvas.drawPath(tri, arrow)
            canvas.restore()
        }
    }
}
