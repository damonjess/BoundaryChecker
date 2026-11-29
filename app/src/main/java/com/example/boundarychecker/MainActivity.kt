package com.example.boundarychecker

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.DialogInterface
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PointF
import android.graphics.drawable.GradientDrawable
import android.location.Location
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.RasterLayer
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.layers.PropertyFactory.circleColor
import org.maplibre.android.style.layers.PropertyFactory.circleRadius
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeColor
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeWidth
import org.maplibre.android.style.layers.PropertyFactory.fillColor
import org.maplibre.android.style.layers.PropertyFactory.fillOpacity
import org.maplibre.android.style.layers.PropertyFactory.lineColor
import org.maplibre.android.style.layers.PropertyFactory.lineDasharray
import org.maplibre.android.style.layers.PropertyFactory.lineOpacity
import org.maplibre.android.style.layers.PropertyFactory.lineWidth
import org.maplibre.android.style.layers.PropertyFactory.textAnchor
import org.maplibre.android.style.layers.PropertyFactory.textColor
import org.maplibre.android.style.layers.PropertyFactory.textField
import org.maplibre.android.style.layers.PropertyFactory.textFont
import org.maplibre.android.style.layers.PropertyFactory.textHaloColor
import org.maplibre.android.style.layers.PropertyFactory.textHaloWidth
import org.maplibre.android.style.layers.PropertyFactory.textOffset
import org.maplibre.android.style.layers.PropertyFactory.textSize
import org.maplibre.android.style.layers.PropertyFactory.visibility
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.android.style.sources.RasterSource
import org.maplibre.android.style.sources.TileSet
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Bottom-bar view mode:
 *  ALL     – public and private layers drawn together
 *  PUBLIC  – adopted roads, rights of way, pavements and open space
 *  PRIVATE – registered freehold plots and restricted roads
 */
enum class LayerMode(val key: String, val label: String) {
    ALL("all", "All"),
    PUBLIC("public", "Public"),
    PRIVATE("private", "Private");

    companion object {
        fun fromKey(value: String?): LayerMode =
            values().firstOrNull { it.key == value } ?: ALL
    }
}

class MainActivity : AppCompatActivity() {

    private lateinit var mapView: MapView
    private lateinit var statusBanner: TextView
    private lateinit var zoomPill: TextView
    private lateinit var btnRecenter: FloatingActionButton
    private lateinit var btnLegend: TextView
    private lateinit var tabAll: TextView
    private lateinit var tabPublic: TextView
    private lateinit var tabPrivate: TextView
    private lateinit var chipPower: TextView
    private lateinit var chipAir: TextView
    private lateinit var chipSat: TextView
    private lateinit var airspaceBanner: TextView
    private lateinit var bannerColumn: View
    private lateinit var topBar: View
    private lateinit var layerScroll: View
    private lateinit var actionRow: View
    private lateinit var searchInput: EditText
    private lateinit var btnClearSearch: TextView
    private lateinit var btnMenu: TextView
    private lateinit var weatherChip: TextView
    private lateinit var btnClearRings: TextView
    private lateinit var notamButton: View
    private lateinit var btnNotam: TextView
    private lateinit var notamBadge: TextView
    private lateinit var notamSpinner: ProgressBar
    private lateinit var crosshairOverlay: ImageView
    private lateinit var btnCrosshair: ImageButton
    private lateinit var btnSnapshot: ImageButton

    private val repository = InspireRepository()
    private val accessRepository = AccessLayersRepository()
    private val airspaceRepository = AirspaceRepository()
    private val searchRepository = SearchRepository()
    private val weatherRepository = WeatherRepository()
    private val notamRepository = NotamRepository()
    private lateinit var savedSpotsRepository: SavedSpotsRepository
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var mapLibreMap: MapLibreMap? = null
    private var loadedStyle: Style? = null
    private var satelliteLayer: RasterLayer? = null
    private var lastBottomInset = 0
    private var lastTopInset = 0

    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private var isReceivingLocationUpdates = false
    private var lastLocation: Location? = null

    private var hasCenteredOnUser = false
    private var isInspectingTap = false
    private var databaseReady = false
    private var accessReady = false
    private var airspaceReady = false

    private lateinit var prefs: SharedPreferences

    private var layerMode = LayerMode.ALL
    private var powerEnabled = false
    private var airEnabled = false
    private var satEnabled = false

    // What the current tab shows. Plots and restricted roads are the private
    // half; adopted roads, rights of way, pavements and open space are public.
    private val showPlots: Boolean get() = layerMode != LayerMode.PUBLIC
    private val showAdoptedRoads: Boolean get() = layerMode != LayerMode.PRIVATE
    private val showProw: Boolean get() = layerMode != LayerMode.PRIVATE
    private val showPublicFootways: Boolean get() = layerMode != LayerMode.PRIVATE
    private val showRestrictedRoads: Boolean get() = layerMode != LayerMode.PUBLIC
    private val showPublicSpaces: Boolean get() = layerMode != LayerMode.PRIVATE
    private val showPlotHighlight: Boolean get() = layerMode != LayerMode.PUBLIC

    private var weatherSnapshot: WeatherSnapshot? = null
    private var weatherJob: Job? = null
    private var pendingWeatherRequest: PendingWeatherRequest? = null

    private data class PendingWeatherRequest(
        val target: LatLng,
        val force: Boolean,
        val showDialog: Boolean,
        val notifyError: Boolean
    )

    private var notamItems: List<Notam> = emptyList()
    private var notamsVisible = false
    private var notamLoading = false
    private var notamJob: Job? = null

    private var ringsCentre: LatLng? = null

    private var isCrosshairMode = false
    private var lastCrosshairCheckAt = 0L
    private var lastAccessResult: AccessCheckResult? = null
    private var savedSpots: List<SavedSpot> = emptyList()
    private var snapshotInProgress = false

    private var lastAirspaceResult: AirspaceCheckResult? = null
    private var lastBoundaryResult: BoundaryResult? = null
    private var lastVerdictHeadline: String = ""
    private var lastVerdictReason: String = ""
    private var lastCheckLat: Double? = null
    private var lastCheckLon: Double? = null
    private var lastCheckAccuracy = 0f
    private var lastCheckWasTap = false

    private var checkJob: Job? = null
    private var renderJob: Job? = null
    private var packsDialog: AlertDialog? = null

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val granted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (granted) {
            startLocationUpdates()
            tryEnableBlueDot()
        } else {
            statusBanner.setBackgroundColor(NEUTRAL_COLOR)
            statusBanner.text =
                "Location permission denied. Tap the map to inspect manually."
        }
    }

    private val packImportLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) importCouncilPack(uri)
    }

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) takeProofSnapshot()
        else toast("Storage permission is needed to save snapshots")
    }

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val location = result.lastLocation ?: return
            lastLocation = location

            centerOnUserIfNeeded()

            if (!isInspectingTap && !isCrosshairMode) {
                runCheck(location.latitude, location.longitude, location.accuracy, isTap = false)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // MapLibre must be initialised before setContentView
        MapLibre.getInstance(this)
        setContentView(R.layout.activity_main)

        mapView = findViewById(R.id.mapView)
        statusBanner = findViewById(R.id.statusBanner)
        zoomPill = findViewById(R.id.zoomPill)
        btnRecenter = findViewById(R.id.btnRecenter)
        btnLegend = findViewById(R.id.btnLegend)
        tabAll = findViewById(R.id.tabAll)
        tabPublic = findViewById(R.id.tabPublic)
        tabPrivate = findViewById(R.id.tabPrivate)
        chipPower = findViewById(R.id.chipPower)
        chipAir = findViewById(R.id.chipAir)
        chipSat = findViewById(R.id.chipSat)
        airspaceBanner = findViewById(R.id.airspaceBanner)
        bannerColumn = findViewById(R.id.bannerColumn)
        topBar = findViewById(R.id.topBar)
        layerScroll = findViewById(R.id.layerScroll)
        actionRow = findViewById(R.id.actionRow)
        searchInput = findViewById(R.id.searchInput)
        btnClearSearch = findViewById(R.id.btnClearSearch)
        btnMenu = findViewById(R.id.btnMenu)
        weatherChip = findViewById(R.id.weatherChip)
        btnClearRings = findViewById(R.id.btnClearRings)
        notamButton = findViewById(R.id.notamButton)
        btnNotam = findViewById(R.id.btnNotam)
        notamBadge = findViewById(R.id.notamBadge)
        notamSpinner = findViewById(R.id.notamSpinner)
        crosshairOverlay = findViewById(R.id.crosshairOverlay)
        btnCrosshair = findViewById(R.id.btnCrosshair)
        btnSnapshot = findViewById(R.id.btnSnapshot)
        savedSpotsRepository = SavedSpotsRepository(this)
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)

        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        layerMode = LayerMode.fromKey(prefs.getString(PREF_LAYER_MODE, LayerMode.ALL.key))
        powerEnabled = prefs.getBoolean(PREF_POWER, false)
        airEnabled = prefs.getBoolean(PREF_AIR, false)
        satEnabled = prefs.getBoolean(PREF_SAT, false)

        statusBanner.setOnClickListener {
            if (isCrosshairMode) setCrosshairMode(false) else exitTapMode()
        }
        airspaceBanner.setOnClickListener { showAirspaceDetails() }
        btnRecenter.setOnClickListener { recenterOnGps() }
        btnLegend.setOnClickListener { showLegend() }
        btnMenu.setOnClickListener { showMainMenu() }
        btnClearSearch.setOnClickListener {
            searchInput.setText("")
            searchInput.requestFocus()
        }
        searchInput.setOnEditorActionListener { _, actionId, event ->
            val submitted = actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER &&
                    event.action == KeyEvent.ACTION_DOWN)
            if (submitted) {
                submitSearch()
                true
            } else {
                false
            }
        }
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                btnClearSearch.visibility =
                    if (s.isNullOrBlank()) View.GONE else View.VISIBLE
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        findViewById<TextView>(R.id.actionStreetView)
            .setOnClickListener { openStreetView() }
        findViewById<TextView>(R.id.actionFindMyStreet)
            .setOnClickListener { openFindMyStreet() }
        findViewById<TextView>(R.id.actionCouncilMap)
            .setOnClickListener { openCouncilMap() }
        findViewById<TextView>(R.id.actionLandRegistry)
            .setOnClickListener { openLandRegistry() }
        findViewById<TextView>(R.id.actionCopyCoords)
            .setOnClickListener { copyCoordinates() }
        findViewById<TextView>(R.id.actionRings)
            .setOnClickListener { addRingsAtCurrentPoint() }
        btnClearRings.setOnClickListener { clearRangeRings() }
        weatherChip.setOnClickListener { onWeatherChipClicked() }
        notamButton.setOnClickListener { onNotamButtonClicked() }
        btnCrosshair.setOnClickListener { toggleCrosshair() }
        btnSnapshot.setOnClickListener { requestProofSnapshot() }
        findViewById<TextView>(R.id.actionSaveSpot)
            .setOnClickListener { showSaveSpotDialog(null) }
        tabAll.setOnClickListener { setLayerMode(LayerMode.ALL) }
        tabPublic.setOnClickListener { setLayerMode(LayerMode.PUBLIC) }
        tabPrivate.setOnClickListener { setLayerMode(LayerMode.PRIVATE) }
        chipPower.setOnClickListener {
            powerEnabled = !powerEnabled
            prefs.edit().putBoolean(PREF_POWER, powerEnabled).apply()
            updateToggleAppearance()
            refreshViewportLayers()
        }
        chipSat.setOnClickListener {
            satEnabled = !satEnabled
            prefs.edit().putBoolean(PREF_SAT, satEnabled).apply()
            updateToggleAppearance()
            applySatelliteState()
        }
        chipAir.setOnClickListener {
            airEnabled = !airEnabled
            prefs.edit().putBoolean(PREF_AIR, airEnabled).apply()
            updateToggleAppearance()
            refreshViewportLayers()
            if (!airEnabled) {
                applyAirspaceResult(null)
            } else {
                val lat = lastCheckLat
                val lon = lastCheckLon
                val location = lastLocation
                when {
                    lat != null && lon != null ->
                        runCheck(lat, lon, lastCheckAccuracy, lastCheckWasTap)
                    location != null ->
                        runCheck(location.latitude, location.longitude, location.accuracy, false)
                }
            }
        }
        updateToggleAppearance()
        applyWindowInsets()

        // Ask for GPS straight away: never wait for the map style to load
        ensureLocationPermission()
        prepareDatabases()

        mapView.onCreate(savedInstanceState)
        mapView.getMapAsync { map ->
            mapLibreMap = map

            map.addOnMapClickListener { point ->
                val savedSpotId = savedSpotAt(map, point)
                if (savedSpotId != null) {
                    showSavedSpotDetails(savedSpotId)
                    true
                } else if (isCrosshairMode) {
                    true
                } else {
                    enterTapMode(point)
                    true
                }
            }
            map.addOnMapLongClickListener { point ->
                showRangeRings(point)
                true
            }
            map.addOnCameraMoveListener {
                if (isCrosshairMode) checkCrosshairCentre()
            }
            map.addOnCameraIdleListener {
                refreshViewportLayers()
                map.cameraPosition.target?.let { refreshWeather(it) }
                if (isCrosshairMode) checkCrosshairCentre(force = true)
            }

            map.setStyle("https://tiles.openfreemap.org/styles/liberty") { style ->
                loadedStyle = style
                addMapLayers(style)
                applySatelliteState()
                applyMapDecorMargins()
                tryEnableBlueDot()
                refreshViewportLayers()
                refreshSavedSpots()
                map.cameraPosition.target?.let { refreshWeather(it) }
                // A fix may have arrived before the style was ready
                centerOnUserIfNeeded()
            }
        }
    }

    // ------------------------------------------------------------------
    // Databases
    // ------------------------------------------------------------------
    private fun prepareDatabases() {
        statusBanner.setBackgroundColor(NEUTRAL_COLOR)
        statusBanner.text = "Preparing offline map data..."
        scope.launch {
            val plotsReady = repository.prepare(this@MainActivity)
            val accessDatabaseReady = accessRepository.prepare(this@MainActivity)
            val airspaceDatabaseReady = airspaceRepository.prepare(this@MainActivity)
            databaseReady = plotsReady
            accessReady = accessDatabaseReady
            airspaceReady = airspaceDatabaseReady

            if (!plotsReady && !accessDatabaseReady && !airspaceDatabaseReady) {
                statusBanner.setBackgroundColor(NEUTRAL_COLOR)
                statusBanner.text =
                    "Offline layers unavailable. Tap the map to inspect manually."
                return@launch
            }

            lastLocation?.let { location ->
                if (!isInspectingTap && !isCrosshairMode) {
                    runCheck(location.latitude, location.longitude, location.accuracy, false)
                }
            }
            refreshViewportLayers()
        }
    }

    // ------------------------------------------------------------------
    // Combined boundary + access check
    // ------------------------------------------------------------------
    private fun runCheck(lat: Double, lon: Double, accuracy: Float, isTap: Boolean) {
        if (!databaseReady && !accessReady && !airspaceReady) {
            statusBanner.setBackgroundColor(NEUTRAL_COLOR)
            statusBanner.text = "Preparing offline map data..."
            return
        }
        lastCheckLat = lat
        lastCheckLon = lon
        lastCheckAccuracy = accuracy
        lastCheckWasTap = isTap
        checkJob?.cancel()
        checkJob = scope.launch {
            val boundary = (if (databaseReady) repository.checkPoint(lat, lon) else null)
                ?: BoundaryResult(false, null, Double.MAX_VALUE, null)
            val access = if (accessReady) {
                accessRepository.checkNearbyAccess(lat, lon)
            } else {
                AccessCheckResult()
            }
            lastAccessResult = access
            val airspace = if ((airEnabled || isCrosshairMode) && airspaceReady) {
                airspaceRepository.checkAirspace(lat, lon)
            } else {
                null
            }
            applyResult(boundary, access, accuracy, isTap)
            applyAirspaceResult(airspace)
            if (isTap) {
                showSelectedPlot(boundary.matchedGeometryWkb)
            } else if (isCrosshairMode) {
                if (boundary.isInside) showSelectedPlot(boundary.matchedGeometryWkb)
                else showSelectedPlot(null)
            }
        }
    }

    private fun applyResult(
        boundary: BoundaryResult,
        access: AccessCheckResult,
        accuracy: Float,
        isTap: Boolean
    ) {
        lastBoundaryResult = boundary
        val hitThreshold = if (isTap || isCrosshairMode) {
            10.0
        } else {
            maxOf(accuracy.toDouble(), 10.0)
        }
        val modeText = when {
            isTap -> "TAP CHECK (tap banner for live GPS)"
            isCrosshairMode -> String.format(
                Locale.UK, "CROSSHAIR | %.5f, %.5f",
                lastCheckLat ?: 0.0, lastCheckLon ?: 0.0
            )
            else -> "GPS ±${accuracy.roundToInt()}m"
        }
        val prow = access.nearestProw
        val osm = access.nearestRestrictedOsm
        val footway = access.nearestPublicFootway
        val adopted = access.nearestAdoptedRoad
        val space = access.insidePublicSpace

        // An explicit OSM access tag outranks a street-name match.
        val onPrivateRoad = osm != null &&
            (osm.category == "private_road" || osm.category == "restricted_road") &&
            osm.distanceMetres <= hitThreshold

        val backgroundColor: Int
        val headline: String
        val reason: String

        when {
            // 1. Council adopted road (Highways Act 1980 s36(6) List of Streets)
            adopted != null && adopted.distanceMetres <= ADOPTED_ROAD_BANNER_RANGE &&
                !onPrivateRoad -> {
                backgroundColor = OUTSIDE_COLOR
                val roadName = adopted.name?.takeIf { it.isNotBlank() }
                    ?: adopted.ref?.takeIf { it.isNotBlank() }
                    ?: "Listed road"
                if (boundary.isInside) {
                    headline = "LIKELY PUBLIC • ADOPTED ROAD ($roadName)"
                    reason = "On Council List of Streets " +
                        "(~${adopted.distanceMetres.roundToInt()}m) • " +
                        "Check pavement verge • $modeText"
                } else {
                    headline = "PUBLIC HIGHWAY • ADOPTED ROAD ($roadName)"
                    reason =
                        "Council-maintained road & outside private plots • $modeText"
                }
            }

            // 2. Public right of way
            prow != null && prow.distanceMetres <= hitThreshold -> {
                backgroundColor = PROW_COLOR
                val reference = prow.refName?.takeIf { it.isNotBlank() } ?: "unref"
                headline = "PUBLIC RIGHT OF WAY • ${routeTypeLabel(prow.routeType)}"
                reason = "$reference (~${prow.distanceMetres.roundToInt()}m) • " +
                    "Right to pass (check TOAL) • $modeText"
            }

            // 3. OSM private / restricted road
            onPrivateRoad -> {
                backgroundColor = INSIDE_COLOR
                headline = "PRIVATE / RESTRICTED ROAD (${osm?.accessTag ?: "unknown"})"
                reason = "Avoid TOAL without permission • $modeText"
            }

            // 4. Inside a public park / open space
            space != null -> {
                backgroundColor = PARK_COLOR
                val spaceName = space.name?.takeIf { it.isNotBlank() }
                    ?: spaceTypeLabel(space.spaceType)
                headline = "PUBLIC PARK / OPEN SPACE ($spaceName)"
                reason = "Public access — check council drone byelaws • $modeText"
            }

            // 5. Inside a registered freehold plot
            boundary.isInside -> {
                backgroundColor = INSIDE_COLOR
                headline = "LIKELY PRIVATE LAND (Plot ${boundary.inspireId ?: "unknown"})"
                reason = "~${boundary.distanceToEdgeMetres.roundToInt()}m from edge • " +
                    "Not on adopted road list • $modeText"
            }

            // 6. Just outside a plot boundary
            boundary.distanceToEdgeMetres < maxOf(accuracy, 4f).toDouble() -> {
                backgroundColor = NEAR_BOUNDARY_COLOR
                headline = "CHECK ON SITE • NEAR BOUNDARY " +
                    "(~${boundary.distanceToEdgeMetres.roundToInt()}m)"
                reason = "Step onto adopted pavement / check Council Map • $modeText"
            }

            // 7. Clear of plots and standing on a public footway / pavement
            footway != null && footway.distanceMetres <= hitThreshold -> {
                backgroundColor = OUTSIDE_COLOR
                headline = "LIKELY PUBLIC PAVEMENT"
                reason = "Outside plots (verify road on Council Map) • $modeText"
            }

            // 8. Clear of plots: warn about unregistered / unadopted estate roads
            else -> {
                backgroundColor = NEAR_BOUNDARY_COLOR
                headline = "CHECK ROAD STATUS (Outside Plots)"
                reason = "Unregistered or unadopted — check Council Map • $modeText"
            }
        }

        lastVerdictHeadline = headline
        lastVerdictReason = reason
        statusBanner.setBackgroundColor(backgroundColor)
        statusBanner.text = "$headline\n$reason"
    }

    private fun routeTypeLabel(routeType: String): String = when (routeType) {
        "footpath" -> "Footpath"
        "bridleway" -> "Bridleway"
        "restricted_byway" -> "Restricted Byway"
        "boat" -> "BOAT"
        else -> routeType.replace('_', ' ')
    }

    private fun spaceTypeLabel(spaceType: String): String = when (spaceType) {
        "park" -> "Public Park"
        "recreation_ground" -> "Recreation Ground"
        "nature_reserve" -> "Nature Reserve"
        "common" -> "Common"
        "village_green" -> "Village Green"
        else -> spaceType.replace('_', ' ')
    }

    // ------------------------------------------------------------------
    // Airspace alert bar (kept separate from the ground status banner)
    // ------------------------------------------------------------------
    private fun applyAirspaceResult(result: AirspaceCheckResult?) {
        lastAirspaceResult = result
        if (!airEnabled || result == null) {
            airspaceBanner.visibility = View.GONE
            return
        }

        val top = result.activeZones.firstOrNull()
        if (top != null) {
            val limits = "(${top.lowerLimit ?: "?"}–${top.upperLimit ?: "?"})"
            val background: Int
            val message: String
            when (top.zoneType) {
                "frz" -> {
                    background = AIR_FRZ_COLOR
                    message = "AIRSPACE: INSIDE FRZ — ${top.name} $limits • Tap for details"
                }
                "prohibited" -> {
                    background = AIR_FRZ_COLOR
                    message = "AIRSPACE: INSIDE PROHIBITED AREA — ${top.name} $limits" +
                        " • Tap for details"
                }
                "restricted" -> {
                    background = AIR_RESTRICTED_COLOR
                    message = "AIRSPACE: RESTRICTED — ${top.name} $limits • Tap for details"
                }
                "danger" -> {
                    background = AIR_RESTRICTED_COLOR
                    message = "AIRSPACE: DANGER — ${top.name} $limits • Tap for details"
                }
                else -> {
                    background = AIR_ATZ_COLOR
                    message = "AIRSPACE: ${top.name} $limits • Tap for details"
                }
            }
            airspaceBanner.visibility = View.VISIBLE
            airspaceBanner.setBackgroundColor(background)
            airspaceBanner.text = message
            return
        }

        val warning = result.nearestWarningZone
        val distance = result.nearestDistanceMetres
        if (warning != null && distance != null) {
            val label = when (warning.zoneType) {
                "prohibited" -> "PROHIBITED AREA"
                "restricted" -> "RESTRICTED AREA"
                else -> "FRZ"
            }
            airspaceBanner.visibility = View.VISIBLE
            airspaceBanner.setBackgroundColor(AIR_NEAR_COLOR)
            airspaceBanner.text = "NEAR $label (~${distance.roundToInt()}m to ${warning.name})" +
                " • Tap for details"
            return
        }

        airspaceBanner.visibility = View.GONE
    }

    private fun showAirspaceDetails() {
        val result = lastAirspaceResult ?: return
        val zones = if (result.activeZones.isNotEmpty()) {
            result.activeZones
        } else {
            listOfNotNull(result.nearestWarningZone)
        }
        if (zones.isEmpty()) return

        val date = result.datasetDate ?: airspaceRepository.datasetDate ?: "unknown"
        val message = buildString {
            zones.forEachIndexed { index, zone ->
                if (index > 0) append("\n\n")
                append(zoneTypeLabel(zone.zoneType)).append(" — ").append(zone.name)
                append('\n')
                if (!zone.code.isNullOrBlank()) append("Code: ").append(zone.code).append('\n')
                append("Limits: ").append(zone.lowerLimit ?: "?").append(" – ")
                append(zone.upperLimit ?: "?").append('\n')
                append("Source: ").append(sourceLabel(zone.source)).append('\n')
                zone.details?.takeIf { it.isNotBlank() }?.let { append(it) }
            }
            append("\n\n")
            append("Dataset build: ").append(date).append('\n')
            append(
                "Permanent zones only (28-day AIRAC). " +
                    "Always check live NOTAMs / Drone Scene before flying."
            )
        }
        AlertDialog.Builder(this)
            .setTitle("Airspace details")
            .setMessage(message)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun zoneTypeLabel(zoneType: String): String = when (zoneType) {
        "frz" -> "FLIGHT RESTRICTION ZONE"
        "prohibited" -> "PROHIBITED AREA"
        "restricted" -> "RESTRICTED AREA"
        "danger" -> "DANGER AREA"
        "atz_ctr" -> "ATZ / CTR"
        else -> zoneType.uppercase()
    }

    private fun sourceLabel(source: String): String = when (source) {
        "nats" -> "NATS UK AIS UAS Restriction Zones"
        "openaip" -> "OpenAIP"
        else -> source
    }

    // ------------------------------------------------------------------
    // Tap-to-inspect
    // ------------------------------------------------------------------
    private fun enterTapMode(point: LatLng) {
        if (isCrosshairMode) exitCrosshairUi()
        checkJob?.cancel()
        isInspectingTap = true
        hideKeyboard()
        actionRow.visibility = View.VISIBLE
        zoomPill.visibility = View.GONE
        showTapMarker(point)
        showSelectedPlot(null)
        runCheck(point.latitude, point.longitude, accuracy = 0f, isTap = true)
    }

    private fun exitTapMode() {
        if (!isInspectingTap) return
        checkJob?.cancel()
        isInspectingTap = false
        actionRow.visibility = View.GONE
        clearTapMarker()
        showSelectedPlot(null)

        val location = lastLocation
        if (location != null) {
            runCheck(location.latitude, location.longitude, location.accuracy, isTap = false)
        } else {
            statusBanner.setBackgroundColor(NEUTRAL_COLOR)
            statusBanner.text = "Waiting for GPS lock..."
        }
        refreshViewportLayers()
    }

    private fun showTapMarker(point: LatLng) {
        val json = "{\"type\":\"Feature\",\"properties\":{},\"geometry\":" +
            "{\"type\":\"Point\",\"coordinates\":[${point.longitude},${point.latitude}]}}"
        loadedStyle?.getSourceAs<GeoJsonSource>(TAP_SOURCE)?.setGeoJson(json)
    }

    private fun clearTapMarker() {
        loadedStyle?.getSourceAs<GeoJsonSource>(TAP_SOURCE)
            ?.setGeoJson(InspireRepository.EMPTY_FEATURE_COLLECTION)
    }

    private fun showSelectedPlot(wkb: ByteArray?) {
        val source = loadedStyle?.getSourceAs<GeoJsonSource>(SELECTED_SOURCE) ?: return
        val json = if (wkb == null) null else InspireRepository.wkbToGeoJson(wkb)
        source.setGeoJson(json ?: InspireRepository.EMPTY_FEATURE_COLLECTION)
    }

    // ------------------------------------------------------------------
    // Map layers
    // ------------------------------------------------------------------
    private fun addMapLayers(style: Style) {
        val empty = InspireRepository.EMPTY_FEATURE_COLLECTION

        // Land Registry plots (bottom)
        style.addSource(GeoJsonSource(PLOTS_SOURCE, empty))
        style.addLayer(
            FillLayer("plots-fill", PLOTS_SOURCE).withProperties(
                fillColor(Color.parseColor("#E53935")),
                fillOpacity(0.25f)
            )
        )
        // Satellite raster goes underneath the plots so red borders stay crisp
        addSatelliteUnderlay(style)

        // Public parks / open space: above the imagery, below plot outlines
        style.addSource(GeoJsonSource(PUBLIC_SPACES_SOURCE, empty))
        style.addLayerBelow(
            FillLayer("public-space-fill", PUBLIC_SPACES_SOURCE).withProperties(
                fillColor(Color.parseColor("#2E7D32")),
                fillOpacity(0.18f)
            ),
            "plots-fill"
        )
        style.addLayerBelow(
            LineLayer("public-space-outline", PUBLIC_SPACES_SOURCE).withProperties(
                lineColor(Color.parseColor("#66BB6A")),
                lineWidth(1.0f)
            ),
            "plots-fill"
        )

        style.addLayer(
            LineLayer("plots-outline", PLOTS_SOURCE).withProperties(
                lineColor(Color.parseColor("#B71C1C")),
                lineWidth(1.5f)
            )
        )

        style.addSource(GeoJsonSource(SELECTED_SOURCE, empty))
        style.addLayer(
            FillLayer("selected-fill", SELECTED_SOURCE).withProperties(
                fillColor(Color.parseColor("#FFB300")),
                fillOpacity(0.45f)
            )
        )
        style.addLayer(
            LineLayer("selected-outline", SELECTED_SOURCE).withProperties(
                lineColor(Color.parseColor("#F57C00")),
                lineWidth(3.0f)
            )
        )

        // Airspace zones: above plots, below PROW/OSM so paths stay crisp
        style.addSource(GeoJsonSource(AIRSPACE_SOURCE, empty))
        val frzFilter = Expression.any(
            Expression.eq(Expression.get("zone_type"), "frz"),
            Expression.eq(Expression.get("zone_type"), "prohibited")
        )
        val restrictedFilter = Expression.any(
            Expression.eq(Expression.get("zone_type"), "restricted"),
            Expression.eq(Expression.get("zone_type"), "danger")
        )
        val atzFilter = Expression.eq(Expression.get("zone_type"), "atz_ctr")

        style.addLayer(
            FillLayer("airspace-frz-fill", AIRSPACE_SOURCE)
                .withProperties(
                    fillColor(Color.parseColor("#D500F9")),
                    fillOpacity(0.22f)
                )
                .withFilter(frzFilter)
        )
        style.addLayer(
            LineLayer("airspace-frz-outline", AIRSPACE_SOURCE)
                .withProperties(
                    lineColor(Color.parseColor("#AA00FF")),
                    lineWidth(2.5f)
                )
                .withFilter(frzFilter)
        )
        style.addLayer(
            FillLayer("airspace-restricted-fill", AIRSPACE_SOURCE)
                .withProperties(
                    fillColor(Color.parseColor("#FF3D00")),
                    fillOpacity(0.18f)
                )
                .withFilter(restrictedFilter)
        )
        style.addLayer(
            LineLayer("airspace-restricted-outline", AIRSPACE_SOURCE)
                .withProperties(
                    lineColor(Color.parseColor("#DD2C00")),
                    lineWidth(2.0f),
                    lineDasharray(arrayOf(2f, 2f))
                )
                .withFilter(restrictedFilter)
        )
        style.addLayer(
            FillLayer("airspace-atz-fill", AIRSPACE_SOURCE)
                .withProperties(
                    fillColor(Color.parseColor("#2979FF")),
                    fillOpacity(0.12f)
                )
                .withFilter(atzFilter)
        )
        style.addLayer(
            LineLayer("airspace-atz-outline", AIRSPACE_SOURCE)
                .withProperties(
                    lineColor(Color.parseColor("#1565C0")),
                    lineWidth(2.0f),
                    lineDasharray(arrayOf(2f, 2f))
                )
                .withFilter(atzFilter)
        )

        // Council Adopted Roads (Section 36(6) List of Streets): bright green
        // and drawn ABOVE Land Registry plots so they stay readable where an
        // adopted road crosses a registered parcel.
        style.addSource(GeoJsonSource(ADOPTED_ROADS_SOURCE, empty))
        style.addLayer(
            LineLayer("adopted-roads", ADOPTED_ROADS_SOURCE).withProperties(
                lineColor(Color.parseColor("#00E676")),
                lineWidth(4.0f),
                lineOpacity(0.75f)
            )
        )

        // Public OSM footways: above plots/airspace, below PROW and private roads
        style.addSource(GeoJsonSource(OSM_SOURCE, empty))
        style.addLayer(
            LineLayer("osm-footway", OSM_SOURCE)
                .withProperties(
                    lineColor(Color.parseColor("#00ACC1")),
                    lineWidth(2.2f),
                    lineDasharray(arrayOf(2f, 2f))
                )
                .withFilter(Expression.eq(Expression.get("category"), "public_footway"))
        )

        // Public Rights of Way (above plots)
        style.addSource(GeoJsonSource(PROW_SOURCE, empty))
        style.addLayer(
            LineLayer("prow-footpath", PROW_SOURCE)
                .withProperties(
                    lineColor(Color.parseColor("#2E7D32")),
                    lineWidth(2.5f),
                    lineDasharray(arrayOf(4f, 2f))
                )
                .withFilter(Expression.eq(Expression.get("route_type"), "footpath"))
        )
        style.addLayer(
            LineLayer("prow-bridleway", PROW_SOURCE)
                .withProperties(
                    lineColor(Color.parseColor("#00897B")),
                    lineWidth(3.0f)
                )
                .withFilter(Expression.eq(Expression.get("route_type"), "bridleway"))
        )
        style.addLayer(
            LineLayer("prow-byway", PROW_SOURCE)
                .withProperties(
                    lineColor(Color.parseColor("#8E24AA")),
                    lineWidth(3.0f)
                )
                .withFilter(
                    Expression.any(
                        Expression.eq(Expression.get("route_type"), "restricted_byway"),
                        Expression.eq(Expression.get("route_type"), "boat")
                    )
                )
        )

        // OSM access tags (above PROW)
        style.addLayer(
            LineLayer("osm-private", OSM_SOURCE)
                .withProperties(
                    lineColor(Color.parseColor("#FF6D00")),
                    lineWidth(3.2f),
                    lineDasharray(arrayOf(2f, 2f))
                )
                .withFilter(Expression.eq(Expression.get("category"), "private_road"))
        )
        style.addLayer(
            LineLayer("osm-restricted", OSM_SOURCE)
                .withProperties(
                    lineColor(Color.parseColor("#FFA000")),
                    lineWidth(2.6f),
                    lineDasharray(arrayOf(2f, 2f))
                )
                .withFilter(Expression.eq(Expression.get("category"), "restricted_road"))
        )
        style.addLayer(
            LineLayer("osm-permissive", OSM_SOURCE)
                .withProperties(
                    lineColor(Color.parseColor("#0288D1")),
                    lineWidth(2.5f),
                    lineDasharray(arrayOf(3f, 2f))
                )
                .withFilter(Expression.eq(Expression.get("category"), "permissive_path"))
        )

        // Overhead power lines and pylon / mast hazards (Power toggle)
        style.addSource(GeoJsonSource(POWER_LINES_SOURCE, empty))
        style.addLayer(
            LineLayer("power-line", POWER_LINES_SOURCE).withProperties(
                lineColor(Color.parseColor("#FFD600")),
                lineWidth(2.5f)
            ).withFilter(Expression.eq(Expression.get("power_type"), "line"))
        )
        style.addLayer(
            LineLayer("power-minor-line", POWER_LINES_SOURCE).withProperties(
                lineColor(Color.parseColor("#FFD600")),
                lineWidth(1.8f)
            ).withFilter(Expression.eq(Expression.get("power_type"), "minor_line"))
        )
        style.addSource(GeoJsonSource(POWER_NODES_SOURCE, empty))
        style.addLayer(
            CircleLayer("power-node", POWER_NODES_SOURCE).withProperties(
                circleRadius(4.5f),
                circleColor(Color.parseColor("#FF6D00")),
                circleStrokeColor(Color.parseColor("#000000")),
                circleStrokeWidth(1.5f)
            )
        )

        // Live NOTAM advisory circles
        style.addSource(GeoJsonSource(NOTAM_SOURCE, empty))
        style.addLayer(
            FillLayer("notam-fill", NOTAM_SOURCE).withProperties(
                fillColor(Color.parseColor("#FF5252")),
                fillOpacity(0.16f),
                visibility(Property.NONE)
            )
        )
        style.addLayer(
            LineLayer("notam-outline", NOTAM_SOURCE).withProperties(
                lineColor(Color.parseColor("#FF1744")),
                lineWidth(2.2f),
                lineDasharray(arrayOf(4f, 3f)),
                visibility(Property.NONE)
            )
        )

        // CAA separation / VLOS range rings
        style.addSource(GeoJsonSource(RINGS_SOURCE, empty))
        style.addLayer(
            LineLayer("range-ring-50", RINGS_SOURCE).withProperties(
                lineColor(Color.parseColor("#00E676")),
                lineWidth(2.0f)
            ).withFilter(Expression.eq(Expression.get("ring"), "50"))
        )
        style.addLayer(
            LineLayer("range-ring-150", RINGS_SOURCE).withProperties(
                lineColor(Color.parseColor("#FFB300")),
                lineWidth(2.0f)
            ).withFilter(Expression.eq(Expression.get("ring"), "150"))
        )
        style.addLayer(
            LineLayer("range-ring-500", RINGS_SOURCE).withProperties(
                lineColor(Color.parseColor("#40C4FF")),
                lineWidth(2.0f),
                lineDasharray(arrayOf(4f, 3f))
            ).withFilter(Expression.eq(Expression.get("ring"), "500"))
        )
        style.addLayer(
            CircleLayer("range-ring-centre", RINGS_SOURCE).withProperties(
                circleRadius(7.0f),
                circleColor(Color.parseColor("#FFD600")),
                circleStrokeColor(Color.parseColor("#000000")),
                circleStrokeWidth(2.0f)
            ).withFilter(Expression.eq(Expression.get("kind"), "centre"))
        )
        style.addLayer(
            SymbolLayer("range-ring-labels", RINGS_SOURCE).withProperties(
                textField(Expression.get("label")),
                textFont(arrayOf("Noto Sans Bold")),
                textSize(11f),
                textColor(Color.WHITE),
                textHaloColor(Color.parseColor("#CC000000")),
                textHaloWidth(1.5f),
                textAnchor("bottom"),
                textOffset(arrayOf(0f, -0.6f))
            ).withFilter(Expression.eq(Expression.get("kind"), "label"))
        )

        // Saved TOAL spots (always visible; names appear from zoom 13)
        style.addSource(GeoJsonSource(SAVED_SPOTS_SOURCE, empty))
        style.addLayer(
            CircleLayer("saved-spot-verified", SAVED_SPOTS_SOURCE).withProperties(
                circleRadius(6.5f),
                circleColor(Color.parseColor("#2E7D32")),
                circleStrokeColor(Color.WHITE),
                circleStrokeWidth(2.0f)
            ).withFilter(
                Expression.eq(
                    Expression.get("status"), SavedSpotsRepository.STATUS_VERIFIED
                )
            )
        )
        style.addLayer(
            CircleLayer("saved-spot-avoid", SAVED_SPOTS_SOURCE).withProperties(
                circleRadius(6.5f),
                circleColor(Color.parseColor("#D32F2F")),
                circleStrokeColor(Color.WHITE),
                circleStrokeWidth(2.0f)
            ).withFilter(
                Expression.eq(
                    Expression.get("status"), SavedSpotsRepository.STATUS_AVOID
                )
            )
        )
        style.addLayer(
            CircleLayer("saved-spot-recon", SAVED_SPOTS_SOURCE).withProperties(
                circleRadius(6.5f),
                circleColor(Color.parseColor("#F9A825")),
                circleStrokeColor(Color.WHITE),
                circleStrokeWidth(2.0f)
            ).withFilter(
                Expression.eq(
                    Expression.get("status"), SavedSpotsRepository.STATUS_RECON
                )
            )
        )
        style.addLayer(
            SymbolLayer("saved-spot-labels", SAVED_SPOTS_SOURCE).withProperties(
                textField(Expression.get("name")),
                textFont(arrayOf("Noto Sans Bold")),
                textSize(11f),
                textColor(Color.WHITE),
                textHaloColor(Color.parseColor("#CC000000")),
                textHaloWidth(1.5f),
                textAnchor("top"),
                textOffset(arrayOf(0f, 1.1f))
            ).withFilter(Expression.gte(Expression.zoom(), 13.0))
        )

        // Tap marker stays on top of everything
        style.addSource(GeoJsonSource(TAP_SOURCE, empty))
        style.addLayer(
            CircleLayer("tap-circle", TAP_SOURCE).withProperties(
                circleRadius(8.0f),
                circleColor(Color.parseColor("#FFD54F")),
                circleStrokeColor(Color.parseColor("#000000")),
                circleStrokeWidth(2.0f)
            )
        )

        applyLayerVisibility()
    }

    /** Show only the half of the data the current tab is about. */
    private fun applyLayerVisibility() {
        val style = loadedStyle ?: return
        fun setVisible(layerId: String, visible: Boolean) {
            style.getLayer(layerId)?.setProperties(
                visibility(if (visible) Property.VISIBLE else Property.NONE)
            )
        }
        setVisible("plots-fill", showPlots)
        setVisible("plots-outline", showPlots)
        setVisible("selected-fill", showPlotHighlight)
        setVisible("selected-outline", showPlotHighlight)
        setVisible("public-space-fill", showPublicSpaces)
        setVisible("public-space-outline", showPublicSpaces)
        setVisible("adopted-roads", showAdoptedRoads)
        for (layerId in PROW_LAYER_IDS) setVisible(layerId, showProw)
        setVisible("osm-footway", showPublicFootways)
        for (layerId in RESTRICTED_ROAD_LAYER_IDS) setVisible(layerId, showRestrictedRoads)
    }

    private fun addSatelliteUnderlay(style: Style) {
        val tiles = TileSet(SATELLITE_TILESET, SATELLITE_TILE_URL)
        tiles.maxZoom = 19f
        style.addSource(RasterSource(SATELLITE_SOURCE, tiles, 256))
        val layer = RasterLayer(SATELLITE_LAYER, SATELLITE_SOURCE).apply {
            setProperties(visibility(if (satEnabled) Property.VISIBLE else Property.NONE))
        }
        style.addLayerBelow(layer, "plots-fill")
        satelliteLayer = layer
    }

    private fun applySatelliteState() {
        satelliteLayer?.setProperties(
            visibility(if (satEnabled) Property.VISIBLE else Property.NONE)
        )
        val style = loadedStyle ?: return
        style.getLayer("plots-outline")?.setProperties(
            lineColor(Color.parseColor("#FF1744")),
            lineWidth(if (satEnabled) 2.8f else 2.2f)
        )
        style.getLayer("plots-fill")?.setProperties(
            fillOpacity(if (satEnabled) 0.22f else 0.25f)
        )
    }

    private fun refreshViewportLayers() {
        val map = mapLibreMap ?: return
        val style = loadedStyle ?: return
        val projection = map.projection ?: return
        val visibleRegion = projection.visibleRegion ?: return
        val bounds = visibleRegion.latLngBounds
        val zoom = map.cameraPosition.zoom
        val empty = InspireRepository.EMPTY_FEATURE_COLLECTION

        renderJob?.cancel()
        renderJob = scope.launch {
            // Airspace zones (optional, zoomed out to whole-region view)
            if (airEnabled && airspaceReady && zoom >= 8.0) {
                style.getSourceAs<GeoJsonSource>(AIRSPACE_SOURCE)?.setGeoJson(
                    airspaceRepository.getAirspaceInBounds(
                        minLat = bounds.latitudeSouth,
                        maxLat = bounds.latitudeNorth,
                        minLon = bounds.longitudeWest,
                        maxLon = bounds.longitudeEast,
                        limit = 500
                    )
                )
            } else {
                style.getSourceAs<GeoJsonSource>(AIRSPACE_SOURCE)?.setGeoJson(empty)
            }

            // Land Registry plots (Private / All)
            if (showPlots && databaseReady && zoom >= 15.0) {
                style.getSourceAs<GeoJsonSource>(PLOTS_SOURCE)?.setGeoJson(
                    repository.getPlotsInBounds(
                        minLat = bounds.latitudeSouth,
                        maxLat = bounds.latitudeNorth,
                        minLon = bounds.longitudeWest,
                        maxLon = bounds.longitudeEast,
                        limit = 1500
                    )
                )
            } else {
                style.getSourceAs<GeoJsonSource>(PLOTS_SOURCE)?.setGeoJson(empty)
            }

            // Council Adopted Roads (Public / All)
            if (showAdoptedRoads && accessReady && zoom >= 13.0) {
                style.getSourceAs<GeoJsonSource>(ADOPTED_ROADS_SOURCE)?.setGeoJson(
                    accessRepository.getAdoptedRoadsInBounds(
                        minLat = bounds.latitudeSouth,
                        maxLat = bounds.latitudeNorth,
                        minLon = bounds.longitudeWest,
                        maxLon = bounds.longitudeEast,
                        limit = 2500
                    )
                )
            } else {
                style.getSourceAs<GeoJsonSource>(ADOPTED_ROADS_SOURCE)?.setGeoJson(empty)
            }

            // Public parks / open space (Public / All)
            if (showPublicSpaces && accessReady && zoom >= 13.0) {
                style.getSourceAs<GeoJsonSource>(PUBLIC_SPACES_SOURCE)?.setGeoJson(
                    accessRepository.getPublicSpacesInBounds(
                        minLat = bounds.latitudeSouth,
                        maxLat = bounds.latitudeNorth,
                        minLon = bounds.longitudeWest,
                        maxLon = bounds.longitudeEast,
                        limit = 500
                    )
                )
            } else {
                style.getSourceAs<GeoJsonSource>(PUBLIC_SPACES_SOURCE)?.setGeoJson(empty)
            }

            // Public Rights of Way (Public / All)
            if (showProw && accessReady && zoom >= 12.5) {
                style.getSourceAs<GeoJsonSource>(PROW_SOURCE)?.setGeoJson(
                    accessRepository.getProwInBounds(
                        minLat = bounds.latitudeSouth,
                        maxLat = bounds.latitudeNorth,
                        minLon = bounds.longitudeWest,
                        maxLon = bounds.longitudeEast,
                        limit = 1000
                    )
                )
            } else {
                style.getSourceAs<GeoJsonSource>(PROW_SOURCE)?.setGeoJson(empty)
            }

            // OSM roads and paths: the source holds both halves, the tab decides
            // which of its layers are visible (see applyLayerVisibility).
            if (accessReady && zoom >= 14.0) {
                style.getSourceAs<GeoJsonSource>(OSM_SOURCE)?.setGeoJson(
                    accessRepository.getOsmAccessInBounds(
                        minLat = bounds.latitudeSouth,
                        maxLat = bounds.latitudeNorth,
                        minLon = bounds.longitudeWest,
                        maxLon = bounds.longitudeEast,
                        limit = 3000
                    )
                )
            } else {
                style.getSourceAs<GeoJsonSource>(OSM_SOURCE)?.setGeoJson(empty)
            }

            // Overhead power lines
            if (powerEnabled && accessReady && zoom >= 13.5) {
                style.getSourceAs<GeoJsonSource>(POWER_LINES_SOURCE)?.setGeoJson(
                    accessRepository.getPowerLinesInBounds(
                        minLat = bounds.latitudeSouth,
                        maxLat = bounds.latitudeNorth,
                        minLon = bounds.longitudeWest,
                        maxLon = bounds.longitudeEast,
                        limit = 2000
                    )
                )
            } else {
                style.getSourceAs<GeoJsonSource>(POWER_LINES_SOURCE)?.setGeoJson(empty)
            }

            // Pylons, poles and masts
            if (powerEnabled && accessReady && zoom >= 14.5) {
                style.getSourceAs<GeoJsonSource>(POWER_NODES_SOURCE)?.setGeoJson(
                    accessRepository.getPowerNodesInBounds(
                        minLat = bounds.latitudeSouth,
                        maxLat = bounds.latitudeNorth,
                        minLon = bounds.longitudeWest,
                        maxLon = bounds.longitudeEast,
                        limit = 4000
                    )
                )
            } else {
                style.getSourceAs<GeoJsonSource>(POWER_NODES_SOURCE)?.setGeoJson(empty)
            }
        }

        zoomPill.visibility = if (showPlots && zoom < 15.0 && !isCrosshairMode) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    // ------------------------------------------------------------------
    // All | Public | Private
    // ------------------------------------------------------------------
    private fun setLayerMode(mode: LayerMode) {
        if (layerMode == mode) {
            styleModeTabs()
            return
        }
        layerMode = mode
        prefs.edit().putString(PREF_LAYER_MODE, mode.key).apply()
        styleModeTabs()
        applyLayerVisibility()
        refreshViewportLayers()
    }

    private fun styleModeTabs() {
        styleModeTab(tabAll, layerMode == LayerMode.ALL, Color.parseColor("#CC1565C0"))
        styleModeTab(
            tabPublic, layerMode == LayerMode.PUBLIC, Color.parseColor("#CC1B8E3B")
        )
        styleModeTab(
            tabPrivate, layerMode == LayerMode.PRIVATE, Color.parseColor("#CCB71C1C")
        )
    }

    private fun styleModeTab(tab: TextView, active: Boolean, activeColor: Int) {
        tab.background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(if (active) activeColor else Color.TRANSPARENT)
        }
        tab.alpha = if (active) 1f else 0.78f
    }

    private fun updateToggleAppearance() {
        styleModeTabs()
        styleChip(chipPower, powerEnabled)
        styleChip(chipAir, airEnabled)
        styleChip(chipSat, satEnabled)
    }

    private fun styleChip(chip: TextView, enabled: Boolean) {
        chip.setBackgroundResource(
            if (enabled) R.drawable.chip_background_on else R.drawable.chip_background
        )
        chip.alpha = if (enabled) 1f else 0.8f
    }

    // ------------------------------------------------------------------
    // Precision crosshair
    // ------------------------------------------------------------------
    private fun toggleCrosshair() {
        setCrosshairMode(!isCrosshairMode)
    }

    private fun setCrosshairMode(enabled: Boolean) {
        if (enabled == isCrosshairMode) return
        checkJob?.cancel()
        if (enabled) {
            isCrosshairMode = true
            isInspectingTap = false
            hideKeyboard()
            clearTapMarker()
            showSelectedPlot(null)
            actionRow.visibility = View.VISIBLE
            zoomPill.visibility = View.GONE
            crosshairOverlay.visibility = View.VISIBLE
            btnCrosshair.setBackgroundResource(R.drawable.circle_button_active)
            if (mapLibreMap == null) toast("Map not ready")
            else checkCrosshairCentre(force = true)
        } else {
            exitCrosshairUi()
            val location = lastLocation
            if (location != null) {
                runCheck(
                    location.latitude, location.longitude,
                    location.accuracy, isTap = false
                )
            } else {
                statusBanner.setBackgroundColor(NEUTRAL_COLOR)
                statusBanner.text = "Waiting for GPS lock..."
            }
            refreshViewportLayers()
        }
    }

    private fun getCrosshairLatLng(): LatLng? {
        val map = mapLibreMap ?: return null
        val mapViewLocation = IntArray(2)
        mapView.getLocationInWindow(mapViewLocation)

        val crosshairLocation = IntArray(2)
        crosshairOverlay.getLocationInWindow(crosshairLocation)

        val x = crosshairLocation[0] + crosshairOverlay.width / 2f - mapViewLocation[0]
        val y = crosshairLocation[1] + crosshairOverlay.height / 2f - mapViewLocation[1]

        return map.projection.fromScreenLocation(PointF(x, y))
    }

    /** Hides the reticle and action row without running a GPS check. */
    private fun exitCrosshairUi() {
        if (!isCrosshairMode) return
        isCrosshairMode = false
        crosshairOverlay.visibility = View.GONE
        btnCrosshair.setBackgroundResource(R.drawable.circle_button_background)
        actionRow.visibility = View.GONE
    }

    private fun checkCrosshairCentre(force: Boolean = false) {
        if (!isCrosshairMode) return
        val target = getCrosshairLatLng() ?: return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastCrosshairCheckAt < 150L) return
        lastCrosshairCheckAt = now
        runCheck(target.latitude, target.longitude, accuracy = 0f, isTap = false)
    }

    // ------------------------------------------------------------------
    // Proof snapshot
    // ------------------------------------------------------------------
    private fun requestProofSnapshot() {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            storagePermissionLauncher.launch(
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            )
            return
        }
        takeProofSnapshot()
    }

    private fun takeProofSnapshot() {
        if (snapshotInProgress) return
        val map = mapLibreMap ?: run {
            toast("Map not ready")
            return
        }
        val coordinates = currentCoordinates()
        if (coordinates == null) {
            toast("No inspected coordinate yet")
            return
        }
        val lat = coordinates.first
        val lon = coordinates.second

        val mode = when {
            isCrosshairMode -> "CROSSHAIR"
            isInspectingTap -> "TAP"
            else -> "LIVE GPS ±${lastCheckAccuracy.roundToInt()}m"
        }
        val info = SnapshotHelper.ProofInfo(
            mode = mode,
            latitude = lat,
            longitude = lon,
            groundVerdict = groundVerdictSummary(),
            groundDetails = groundDetailSummary(),
            airspaceStatus = airspaceSnapshotSummary()
        )
        snapshotInProgress = true
        try {
            map.snapshot { mapBitmap ->
                scope.launch {
                    val uri = SnapshotHelper.saveToGallery(
                        this@MainActivity, mapBitmap, info, isCrosshairMode
                    )
                    snapshotInProgress = false
                    if (uri == null) {
                        toast("Could not save snapshot")
                        return@launch
                    }
                    Snackbar.make(
                        findViewById(R.id.rootContainer),
                        "Proof snapshot saved to Gallery",
                        Snackbar.LENGTH_LONG
                    ).setAction("Share") { shareSnapshot(uri) }.show()
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            snapshotInProgress = false
            toast("Snapshot failed")
        }
    }

    private fun shareSnapshot(uri: Uri) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Share proof snapshot"))
    }

    private fun groundVerdictSummary(): String =
        lastVerdictHeadline.ifBlank { "OUTSIDE REGISTERED PLOTS" }

    private fun groundDetailSummary(): String {
        val parts = ArrayList<String>()
        if (lastVerdictReason.isNotBlank()) {
            parts.add(lastVerdictReason)
        }
        val boundary = lastBoundaryResult
        if (boundary?.isInside == true) {
            parts.add("~${boundary.distanceToEdgeMetres.roundToInt()} m from edge")
        }
        lastAccessResult?.nearestAdoptedRoad?.let {
            parts.add("adopted road ~${it.distanceMetres.roundToInt()} m")
        }
        lastAccessResult?.insidePublicSpace?.let {
            parts.add("open space ${it.name ?: spaceTypeLabel(it.spaceType)}")
        }
        lastAccessResult?.nearestProw?.let {
            parts.add("PROW ${routeTypeLabel(it.routeType)} ~${it.distanceMetres.roundToInt()} m")
        }
        lastAccessResult?.nearestRestrictedOsm?.let {
            parts.add("OSM ${it.category} ~${it.distanceMetres.roundToInt()} m")
        }
        lastAccessResult?.nearestPublicFootway?.let {
            parts.add("footway ~${it.distanceMetres.roundToInt()} m")
        }
        return parts.joinToString(" · ")
    }

    private fun airspaceSnapshotSummary(): String {
        val active = lastAirspaceResult?.activeZones?.firstOrNull()
        val base = when {
            !airEnabled && !isCrosshairMode -> "LAYER OFF"
            active != null -> "${zoneTypeLabel(active.zoneType)} ${active.name} " +
                "(${active.lowerLimit ?: "?"}–${active.upperLimit ?: "?"})"
            else -> {
                val warning = lastAirspaceResult?.nearestWarningZone
                if (warning != null) {
                    "NEAR ${zoneTypeLabel(warning.zoneType)} ${warning.name} " +
                        "(~${warning.distanceMetres.roundToInt()} m)"
                } else {
                    "CLEAR"
                }
            }
        }
        val notams = if (notamItems.isEmpty()) "" else " · NOTAMs ${notamItems.size} nearby"
        return base + notams
    }

    // ------------------------------------------------------------------
    // Saved TOAL spots
    // ------------------------------------------------------------------
    private fun savedSpotAt(map: MapLibreMap, point: LatLng): Long? = try {
        val projection = map.projection ?: return null
        val screenPoint = projection.toScreenLocation(point)
        map.queryRenderedFeatures(screenPoint, *SAVED_SPOT_LAYER_IDS)
            .firstOrNull()
            ?.getStringProperty("spot_id")
            ?.toLongOrNull()
    } catch (e: Exception) {
        null
    }

    private fun refreshSavedSpots() {
        scope.launch {
            val spots = withContext(Dispatchers.IO) { savedSpotsRepository.getAll() }
            savedSpots = spots
            val source = loadedStyle?.getSourceAs<GeoJsonSource>(SAVED_SPOTS_SOURCE)
                ?: return@launch
            source.setGeoJson(savedSpotsGeoJson(spots))
        }
    }

    private fun savedSpotsGeoJson(spots: List<SavedSpot>): String {
        val features = spots.map { spot ->
            "{\"type\":\"Feature\",\"properties\":{" +
                "\"spot_id\":${spot.id},\"name\":\"${escapeJson(spot.name)}\"," +
                "\"status\":\"${spot.status}\"},\"geometry\":{\"type\":\"Point\"," +
                "\"coordinates\":[${spot.lon},${spot.lat}]}}"
        }
        return "{\"type\":\"FeatureCollection\",\"features\":[" +
            features.joinToString(",") + "]}"
    }

    private fun showSaveSpotDialog(existing: SavedSpot?) {
        val coordinates = if (existing != null) {
            existing.lat to existing.lon
        } else {
            currentCoordinates()
        }
        if (coordinates == null) {
            toast("Tap the map or wait for GPS first")
            return
        }
        val lat = coordinates.first
        val lon = coordinates.second
        val inspireId = existing?.inspireId
            ?: lastBoundaryResult?.takeIf { it.isInside }?.inspireId

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
        }
        container.addView(TextView(this).apply {
            text = String.format(Locale.UK, "Coordinates: %.6f, %.6f", lat, lon)
            setTextColor(Color.parseColor("#DDDDDD"))
            textSize = 12f
        })
        if (!inspireId.isNullOrBlank()) {
            container.addView(TextView(this).apply {
                text = "INSPIRE ID: $inspireId"
                setTextColor(Color.parseColor("#DDDDDD"))
                textSize = 12f
                setPadding(0, dp(4), 0, dp(8))
            })
        } else {
            container.setPadding(dp(20), dp(4), dp(20), dp(8))
        }

        val nameInput = EditText(this).apply {
            hint = "Spot name (e.g. field gate TOAL)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setText(existing?.name ?: "")
        }
        container.addView(nameInput)

        val statusGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            setPadding(0, dp(6), 0, dp(4))
        }
        val verified = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Verified public"
            isChecked = existing == null || existing.status == SavedSpotsRepository.STATUS_VERIFIED
        }
        val avoid = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Avoid / private"
            isChecked = existing?.status == SavedSpotsRepository.STATUS_AVOID
        }
        val recon = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Needs recon"
            isChecked = existing?.status == SavedSpotsRepository.STATUS_RECON
        }
        statusGroup.addView(verified)
        statusGroup.addView(avoid)
        statusGroup.addView(recon)
        container.addView(statusGroup)

        val notesInput = EditText(this).apply {
            hint = "Notes (access, hazards, gate codes)"
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 2
            maxLines = 5
            setText(existing?.notes ?: "")
        }
        container.addView(notesInput)

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Save TOAL spot" else "Edit TOAL spot")
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val name = nameInput.text.toString().trim()
                if (name.isEmpty()) {
                    nameInput.error = "Enter a name"
                    return@setOnClickListener
                }
                val status = when (statusGroup.checkedRadioButtonId) {
                    avoid.id -> SavedSpotsRepository.STATUS_AVOID
                    recon.id -> SavedSpotsRepository.STATUS_RECON
                    else -> SavedSpotsRepository.STATUS_VERIFIED
                }
                val spot = SavedSpot(
                    id = existing?.id ?: 0L,
                    name = name,
                    lat = lat,
                    lon = lon,
                    status = status,
                    notes = notesInput.text.toString().trim().takeIf { it.isNotEmpty() },
                    inspireId = inspireId?.takeIf { it.isNotBlank() },
                    createdUtc = existing?.createdUtc ?: utcTimestamp()
                )
                scope.launch {
                    val saved = withContext(Dispatchers.IO) {
                        if (existing == null) {
                            savedSpotsRepository.insert(spot) > 0
                        } else {
                            savedSpotsRepository.update(spot) > 0
                        }
                    }
                    if (saved) {
                        toast(if (existing == null) "Spot saved" else "Spot updated")
                        refreshSavedSpots()
                        dialog.dismiss()
                    } else {
                        toast("Could not save spot")
                    }
                }
            }
        }
        dialog.show()
    }

    private fun showSavedSpotsList() {
        scope.launch {
            val spots = withContext(Dispatchers.IO) { savedSpotsRepository.getAll() }
            if (spots.isEmpty()) {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Saved Spots")
                    .setMessage(
                        "No saved spots yet.\n\nUse Save Spot from the tap / crosshair " +
                            "action bar to record a TOAL location."
                    )
                    .setPositiveButton("Close", null)
                    .show()
                return@launch
            }
            val labels = spots.map {
                "${it.name}\n${SavedSpotsRepository.statusLabel(it.status)} · " +
                    String.format(Locale.UK, "%.5f, %.5f", it.lat, it.lon)
            }.toTypedArray()
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Saved Spots")
                .setItems(labels) { _, which ->
                    showSavedSpotDetails(spots[which].id)
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    private fun showSavedSpotDetails(id: Long) {
        scope.launch {
            val spot = withContext(Dispatchers.IO) {
                savedSpotsRepository.getById(id)
            }
            if (spot == null) {
                toast("Spot not found")
                return@launch
            }
            showSpotDetailsDialog(spot)
        }
    }

    private fun showSpotDetailsDialog(spot: SavedSpot) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(8))
        }
        container.addView(TextView(this).apply {
            text = spot.name
            setTextColor(Color.WHITE)
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        container.addView(TextView(this).apply {
            text = SavedSpotsRepository.statusLabel(spot.status).uppercase(Locale.UK)
            setTextColor(SavedSpotsRepository.statusColor(spot.status))
            textSize = 12f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(4), 0, dp(8))
        })
        container.addView(TextView(this).apply {
            text = String.format(Locale.UK, "%.6f, %.6f", spot.lat, spot.lon)
            setTextColor(Color.parseColor("#DDDDDD"))
            textSize = 13f
        })
        container.addView(TextView(this).apply {
            text = "Saved ${spot.createdUtc} UTC" +
                (spot.inspireId?.let { " · INSPIRE $it" } ?: "")
            setTextColor(Color.parseColor("#AAAAAA"))
            textSize = 12f
            setPadding(0, dp(4), 0, dp(8))
        })
        container.addView(TextView(this).apply {
            text = spot.notes?.takeIf { it.isNotBlank() } ?: "No notes"
            setTextColor(Color.parseColor("#DDDDDD"))
            textSize = 13f
            setPadding(0, dp(4), 0, dp(10))
        })

        fun actionButton(label: String): Button = Button(this).apply {
            text = label
            textSize = 13f
        }
        val firstRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val flyTo = actionButton("Fly To")
        val navigate = actionButton("Navigate")
        firstRow.addView(flyTo, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        firstRow.addView(navigate, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val secondRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val edit = actionButton("Edit")
        val delete = actionButton("Delete")
        secondRow.addView(edit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        secondRow.addView(delete, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        container.addView(firstRow)
        container.addView(secondRow)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Saved spot")
            .setView(ScrollView(this).apply { addView(container) })
            .setNegativeButton("Close", null)
            .create()
        flyTo.setOnClickListener {
            dialog.dismiss()
            flyToSavedSpot(spot)
        }
        navigate.setOnClickListener {
            dialog.dismiss()
            navigateToSavedSpot(spot)
        }
        edit.setOnClickListener {
            dialog.dismiss()
            showSaveSpotDialog(spot)
        }
        delete.setOnClickListener {
            dialog.dismiss()
            confirmDeleteSavedSpot(spot)
        }
        dialog.show()
    }

    private fun flyToSavedSpot(spot: SavedSpot) {
        if (isInspectingTap) {
            isInspectingTap = false
            actionRow.visibility = View.GONE
            clearTapMarker()
            showSelectedPlot(null)
        }
        mapLibreMap?.animateCamera(
            CameraUpdateFactory.newLatLngZoom(LatLng(spot.lat, spot.lon), 17.0),
            800
        )
    }

    private fun navigateToSavedSpot(spot: SavedSpot) {
        val navigation = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("google.navigation:q=${spot.lat},${spot.lon}")
        )
        try {
            startActivity(navigation)
            return
        } catch (e: Exception) {
            // Fall through to the geo URI.
        }
        try {
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("geo:${spot.lat},${spot.lon}?q=${spot.lat},${spot.lon}")
                )
            )
        } catch (e: Exception) {
            toast("No navigation app available")
        }
    }

    private fun confirmDeleteSavedSpot(spot: SavedSpot) {
        AlertDialog.Builder(this)
            .setMessage("Delete \"${spot.name}\"?")
            .setPositiveButton("Delete") { _, _ ->
                scope.launch {
                    withContext(Dispatchers.IO) {
                        savedSpotsRepository.delete(spot.id)
                    }
                    refreshSavedSpots()
                    toast("Spot deleted")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun utcTimestamp(): String = SimpleDateFormat(
        "yyyy-MM-dd HH:mm:ss", Locale.UK
    ).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())

    private fun escapeJson(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", " ")
        .replace("\r", "")

    // ------------------------------------------------------------------
    // Weather chip (Open-Meteo)
    // ------------------------------------------------------------------
    private fun refreshWeather(
        target: LatLng,
        force: Boolean = false,
        showDialog: Boolean = false,
        notifyError: Boolean = false
    ) {
        if (weatherJob?.isActive == true) {
            pendingWeatherRequest = PendingWeatherRequest(
                target, force, showDialog, notifyError
            )
            return
        }
        if (weatherSnapshot == null) weatherChip.text = "Weather loading…"
        weatherJob = scope.launch {
            val snapshot = weatherRepository.getWeather(
                target.latitude, target.longitude, force
            )
            if (snapshot == null) {
                if (weatherSnapshot == null) weatherChip.text = "Weather —"
                else updateWeatherChip()
                if (notifyError) toast("Weather unavailable — check connection")
            } else {
                weatherSnapshot = snapshot
                updateWeatherChip()
                if (showDialog) showWeatherDialog()
            }

            // A cold start can request weather for the map's default centre
            // before GPS recentres it; run the latest queued centre now.
            val pending = pendingWeatherRequest
            pendingWeatherRequest = null
            weatherJob = null
            pending?.let {
                refreshWeather(
                    it.target, it.force, it.showDialog, it.notifyError
                )
            }
        }
    }

    private fun updateWeatherChip() {
        val snapshot = weatherSnapshot ?: return
        val wind80 = snapshot.wind80Mph?.roundToInt()?.toString() ?: "—"
        val sunset = snapshot.sunset ?: "--:--"
        val label = "${snapshot.wind10Mph.roundToInt()} mph " +
            "(G${snapshot.gustMph.roundToInt()}) • 80m: $wind80 • ☀ $sunset"
        val text = SpannableString("● $label")
        text.setSpan(
            ForegroundColorSpan(snapshot.riskColor()),
            0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        weatherChip.text = text
    }

    private fun onWeatherChipClicked() {
        val target = mapLibreMap?.cameraPosition?.target
            ?: lastLocation?.let { LatLng(it.latitude, it.longitude) }
        if (target == null) {
            toast("Map centre not ready")
            return
        }
        if (weatherSnapshot == null) {
            refreshWeather(target, force = true, showDialog = true, notifyError = true)
        } else {
            showWeatherDialog()
        }
    }

    private fun showWeatherDialog() {
        val snapshot = weatherSnapshot ?: return
        val wind80 = snapshot.wind80Mph?.let { "${it.roundToInt()} mph" } ?: "—"
        val wind120 = snapshot.wind120Mph?.let { "${it.roundToInt()} mph" } ?: "—"
        val rain = snapshot.rainProbability?.let { "$it%" } ?: "—"
        val civilTwilight = snapshot.sunset?.let { addMinutes(it, 30) } ?: "—"
        val message = buildString {
            append("Surface 10m: ").append(snapshot.wind10Mph.roundToInt())
            append(" mph, gusts ").append(snapshot.gustMph.roundToInt()).append(" mph\n")
            append("Direction: ").append(snapshot.compassDirection)
            append(" (").append(snapshot.windDirectionDeg).append("°)\n")
            append("80m wind: ").append(wind80).append('\n')
            append("120m wind: ").append(wind120).append('\n')
            append("Rain probability: ").append(rain).append("\n\n")
            append("Sunrise: ").append(snapshot.sunrise ?: "—").append('\n')
            append("Sunset: ").append(snapshot.sunset ?: "—").append('\n')
            append("Civil twilight: ~").append(civilTwilight)
            append(" (sunset + 30 min)\n\n")
            append("Updated ").append(formatClock(snapshot.fetchedAtMillis))
            append(" · Open-Meteo")
        }
        AlertDialog.Builder(this)
            .setTitle("Altitude wind & daylight")
            .setMessage(message)
            .setPositiveButton("Refresh") { _, _ ->
                val target = mapLibreMap?.cameraPosition?.target
                if (target == null) {
                    toast("Map centre not ready")
                } else {
                    refreshWeather(
                        target, force = true, showDialog = true, notifyError = true
                    )
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun formatClock(millis: Long): String =
        SimpleDateFormat("HH:mm", Locale.UK).format(Date(millis))

    private fun addMinutes(time: String, minutes: Int): String {
        val parts = time.split(":")
        val hours = parts.getOrNull(0)?.toIntOrNull() ?: 0
        val mins = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val total = hours * 60 + mins + minutes
        return String.format(Locale.UK, "%02d:%02d", (total / 60) % 24, total % 60)
    }

    // ------------------------------------------------------------------
    // CAA separation / VLOS range rings
    // ------------------------------------------------------------------
    private fun addRingsAtCurrentPoint() {
        val coordinates = currentCoordinates()
        if (coordinates == null) {
            toast("Tap the map or wait for GPS first")
            return
        }
        showRangeRings(LatLng(coordinates.first, coordinates.second))
    }

    private fun showRangeRings(centre: LatLng) {
        val source = loadedStyle?.getSourceAs<GeoJsonSource>(RINGS_SOURCE)
        if (source == null) {
            toast("Map not ready")
            return
        }
        ringsCentre = centre
        source.setGeoJson(buildRingsGeoJson(centre))
        btnClearRings.visibility = View.VISIBLE
    }

    private fun clearRangeRings() {
        ringsCentre = null
        loadedStyle?.getSourceAs<GeoJsonSource>(RINGS_SOURCE)
            ?.setGeoJson(InspireRepository.EMPTY_FEATURE_COLLECTION)
        btnClearRings.visibility = View.GONE
    }

    /** Three true spherical circles (72 vertices each) plus north labels. */
    private fun buildRingsGeoJson(centre: LatLng): String {
        val features = ArrayList<String>()

        fun addRing(radiusMetres: Double, ring: String, label: String) {
            val coordinates = ArrayList<String>(73)
            for (i in 0..72) {
                val point = destinationPoint(centre, i * 5.0, radiusMetres)
                coordinates.add("[${point.second},${point.first}]")
            }
            features.add(
                "{\"type\":\"Feature\",\"properties\":{\"kind\":\"ring\"," +
                    "\"ring\":\"$ring\"},\"geometry\":{\"type\":\"Polygon\"," +
                    "\"coordinates\":[[${coordinates.joinToString(",")}]]}}"
            )
            val north = destinationPoint(centre, 0.0, radiusMetres)
            features.add(
                "{\"type\":\"Feature\",\"properties\":{\"kind\":\"label\"," +
                    "\"label\":\"$label\"},\"geometry\":{\"type\":\"Point\"," +
                    "\"coordinates\":[${north.second},${north.first}]}}"
            )
        }

        addRing(50.0, "50", "50m")
        addRing(150.0, "150", "150m")
        addRing(500.0, "500", "500m")

        features.add(
            "{\"type\":\"Feature\",\"properties\":{\"kind\":\"label\"," +
                "\"label\":\"TOAL\"},\"geometry\":{\"type\":\"Point\"," +
                "\"coordinates\":[${centre.longitude},${centre.latitude}]}}"
        )
        features.add(
            "{\"type\":\"Feature\",\"properties\":{\"kind\":\"centre\"}," +
                "\"geometry\":{\"type\":\"Point\",\"coordinates\":" +
                "[${centre.longitude},${centre.latitude}]}}"
        )
        return "{\"type\":\"FeatureCollection\",\"features\":[" +
            features.joinToString(",") + "]}"
    }

    /** Spherical destination point (metres, WGS84 mean radius). */
    private fun destinationPoint(
        origin: LatLng,
        bearingDegrees: Double,
        distanceMetres: Double
    ): Pair<Double, Double> {
        val angular = distanceMetres / 6_371_008.8
        val bearing = Math.toRadians(bearingDegrees)
        val lat1 = Math.toRadians(origin.latitude)
        val lon1 = Math.toRadians(origin.longitude)
        val lat2 = asin(
            sin(lat1) * cos(angular) + cos(lat1) * sin(angular) * cos(bearing)
        )
        val lon2 = lon1 + atan2(
            sin(bearing) * sin(angular) * cos(lat1),
            cos(angular) - sin(lat1) * sin(lat2)
        )
        val lon = ((Math.toDegrees(lon2) + 540.0) % 360.0) - 180.0
        return Math.toDegrees(lat2) to lon
    }

    // ------------------------------------------------------------------
    // On-demand live NOTAMs
    // ------------------------------------------------------------------
    private fun onNotamButtonClicked() {
        if (notamLoading) return
        val target = mapLibreMap?.cameraPosition?.target
            ?: lastLocation?.let { LatLng(it.latitude, it.longitude) }
        if (target == null) {
            toast("Map centre not ready")
            return
        }

        notamLoading = true
        notamButton.isEnabled = false
        btnNotam.text = ""
        notamSpinner.visibility = View.VISIBLE

        notamJob = scope.launch {
            val result = notamRepository.loadNotams(target.latitude, target.longitude)
            notamLoading = false
            notamButton.isEnabled = true
            btnNotam.text = "N"
            notamSpinner.visibility = View.GONE

            if (result.error != null) {
                toast("NOTAM feed unavailable — check connection")
                updateNotamBadge()
                return@launch
            }

            notamItems = result.notams
            notamsVisible = notamItems.isNotEmpty()
            renderNotams()
            applyNotamVisibility()
            updateNotamBadge()
            showNotamDialog()
        }
    }

    private fun renderNotams() {
        val source = loadedStyle?.getSourceAs<GeoJsonSource>(NOTAM_SOURCE) ?: return
        if (notamItems.isEmpty()) {
            source.setGeoJson(InspireRepository.EMPTY_FEATURE_COLLECTION)
            return
        }
        val features = ArrayList<String>(notamItems.size)
        for (notam in notamItems) {
            val radius = maxOf(notam.radiusNm, 0.2) * 1852.0
            val coordinates = ArrayList<String>(49)
            for (i in 0..48) {
                val point = destinationPoint(
                    LatLng(notam.latitude, notam.longitude), i * 7.5, radius
                )
                coordinates.add("[${point.second},${point.first}]")
            }
            features.add(
                "{\"type\":\"Feature\",\"properties\":{\"id\":\"" +
                    notam.id.replace("\"", "") + "\"},\"geometry\":" +
                    "{\"type\":\"Polygon\",\"coordinates\":[[" +
                    coordinates.joinToString(",") + "]]}}"
            )
        }
        source.setGeoJson(
            "{\"type\":\"FeatureCollection\",\"features\":[" +
                features.joinToString(",") + "]}"
        )
    }

    private fun applyNotamVisibility() {
        val style = loadedStyle ?: return
        val state = if (notamsVisible) Property.VISIBLE else Property.NONE
        style.getLayer("notam-fill")?.setProperties(visibility(state))
        style.getLayer("notam-outline")?.setProperties(visibility(state))
    }

    private fun updateNotamBadge() {
        if (notamItems.isEmpty()) {
            notamBadge.visibility = View.GONE
            return
        }
        notamBadge.text = if (notamItems.size > 99) "99" else notamItems.size.toString()
        notamBadge.visibility = View.VISIBLE
    }

    private fun showNotamDialog() {
        if (notamItems.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Live NOTAMs")
                .setMessage(
                    "No low-level NOTAMs within 25 km of the map centre." +
                        "\n\nAlways verify with Drone Scene before flying."
                )
                .setPositiveButton("Close", null)
                .setNegativeButton("Drone Scene") { _, _ ->
                    openUrl("https://dronescene.co.uk/")
                }
                .show()
            return
        }

        val text = TextView(this).apply {
            setPadding(dp(20), dp(8), dp(20), dp(4))
            textSize = 12f
            setTextIsSelectable(true)
            text = notamDialogMessage()
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Nearby NOTAMs (${notamItems.size})")
            .setView(ScrollView(this).apply { addView(text) })
            .setPositiveButton("Close", null)
            .setNegativeButton("Drone Scene") { _, _ ->
                openUrl("https://dronescene.co.uk/")
            }
            .setNeutralButton(
                if (notamsVisible) "Hide circles" else "Show circles", null
            )
            .create()

        dialog.setOnShowListener {
            val toggle = dialog.getButton(DialogInterface.BUTTON_NEUTRAL)
            toggle.setOnClickListener {
                notamsVisible = !notamsVisible
                applyNotamVisibility()
                toggle.text = if (notamsVisible) "Hide circles" else "Show circles"
            }
        }
        dialog.show()
    }

    private fun notamDialogMessage(): String = buildString {
        notamItems.forEachIndexed { index, notam ->
            if (index > 0) append("\n\n")
            append(notam.id).append(" · ")
            append(formatNotamDistance(notam.distanceMetres)).append('\n')
            val radius = if (notam.radiusNm <= 0.0) {
                "<0.5"
            } else {
                String.format(Locale.UK, "%.1f", notam.radiusNm)
            }
            append("Radius ").append(radius).append(" NM · ")
            append(flightLevelLabel(notam.lowerFl, lower = true)).append(" – ")
            append(flightLevelLabel(notam.upperFl, lower = false)).append('\n')
            append("Active ").append(NotamRepository.formatUtc(notam.startMillis))
            append(" to ").append(NotamRepository.formatUtc(notam.endMillis))
            append('\n')
            append(NotamRepository.decodeItemE(notam.itemE))
        }
        append("\n\nLive NATS PIB feed · low-level, within 25 km, active now or next 24 h.")
        append(" Verify on Drone Scene before flying.")
    }

    private fun flightLevelLabel(flightLevel: Int?, lower: Boolean): String {
        if (flightLevel == null) return "?"
        if (lower && flightLevel <= 0) return "SFC"
        if (!lower && flightLevel >= 999) return "UNL"
        return "FL$flightLevel (" +
            String.format(Locale.UK, "%,d", flightLevel * 100) + " ft)"
    }

    private fun formatNotamDistance(metres: Double): String = if (metres < 1000.0) {
        "${metres.roundToInt()} m from centre"
    } else {
        String.format(Locale.UK, "%.1f km from centre", metres / 1000.0)
    }

    // ------------------------------------------------------------------
    // System bar insets
    // ------------------------------------------------------------------
    private fun applyWindowInsets() {
        val root = findViewById<View>(R.id.rootContainer)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            lastBottomInset = bars.bottom
            lastTopInset = bars.top
            applyTopInset(topBar, TOP_BAR_MARGIN_DP, bars.top)
            applyBottomInset(
                layerScroll, LAYER_BAR_MARGIN_DP, CONTROLS_EXTRA_BOTTOM_DP, bars.bottom
            )
            applyBottomInset(
                zoomPill, ZOOM_PILL_MARGIN_DP, CONTROLS_EXTRA_BOTTOM_DP, bars.bottom
            )
            applyBottomInset(
                btnRecenter, RECENTER_MARGIN_DP, CONTROLS_EXTRA_BOTTOM_DP, bars.bottom
            )
            applyMapDecorMargins()
            insets
        }
        // Keep the compass clear of a changing top bar / banner height
        val relayoutCompass = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyMapDecorMargins()
        }
        topBar.addOnLayoutChangeListener(relayoutCompass)
        bannerColumn.addOnLayoutChangeListener(relayoutCompass)
        ViewCompat.requestApplyInsets(root)
    }

    private fun applyTopInset(view: View, baseDp: Int, inset: Int) {
        val params = view.layoutParams as ViewGroup.MarginLayoutParams
        val desired = dp(baseDp) + inset
        if (params.topMargin != desired) {
            params.topMargin = desired
            view.layoutParams = params
        }
    }

    private fun applyBottomInset(view: View, baseDp: Int, extraDp: Int, inset: Int) {
        val params = view.layoutParams as ViewGroup.MarginLayoutParams
        val desired = dp(baseDp + extraDp) + inset
        if (params.bottomMargin != desired) {
            params.bottomMargin = desired
            view.layoutParams = params
        }
    }

    private fun applyMapDecorMargins() {
        val map = mapLibreMap ?: return
        val bottom = dp(MAP_DECOR_BOTTOM_MARGIN_DP) + lastBottomInset
        map.uiSettings.setAttributionMargins(dp(MAP_ATTRIBUTION_LEFT_DP), 0, 0, bottom)
        map.uiSettings.setLogoMargins(dp(MAP_LOGO_LEFT_DP), 0, 0, bottom)
        // Compass: below the status bar and below the top bar / banners
        val belowStatusBar = lastTopInset + dp(MAP_COMPASS_TOP_MARGIN_DP)
        val chromeBottom = maxOf(topBar.bottom, bannerColumn.bottom)
        val belowBanner = chromeBottom + dp(MAP_COMPASS_BANNER_GAP_DP)
        map.uiSettings.setCompassMargins(
            0,
            maxOf(belowStatusBar, belowBanner),
            dp(MAP_COMPASS_RIGHT_MARGIN_DP),
            0
        )
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).roundToInt()

    private fun showLegend() {
        val message = buildString {
            append("PLOTS (red)\n")
            append("HM Land Registry INSPIRE freehold parcels.\n\n")
            append("ADOPTED ROADS (Council List of Streets)\n")
            append("Bright green line — Council Adopted Road (List of Streets)\n\n")
            append("PUBLIC OPEN SPACE\n")
            append("Soft green fill — Public Park / Open Space\n\n")
            append("PUBLIC RIGHTS OF WAY\n")
            append("Green dashed – footpath\n")
            append("Teal – bridleway\n")
            append("Purple – restricted byway / BOAT\n\n")
            append("OSM ACCESS TAGS\n")
            append("Orange dashed – private / no access\n")
            append("Amber dashed – customers, delivery, destination, agricultural, forestry\n")
            append("Blue dashed – permissive\n")
            append("Cyan dashed – public footway / pavement (OSM)\n\n")
            append("POWER LINES / MASTS (optional — Power toggle)\n")
            append("Yellow – overhead power line (thick = line, thin = minor line)\n")
            append("Orange dark-ringed dot – pylon / pole / mast\n\n")
            append("CAA RANGE RINGS (long-press map or Rings)\n")
            append("Green 50 m – A2 CofC separation\n")
            append("Amber 150 m – A3 separation\n")
            append("Cyan dashed 500 m – VLOS\n\n")
            append("LIVE NOTAMs (N button)\n")
            append("Amber-red dashed circles – temporary restrictions within 25 km\n\n")
            append("AIRSPACE (optional — Air toggle)\n")
            append("Magenta fill – FRZ / prohibited area\n")
            append("Orange-red fill – restricted / danger area\n")
            append("Blue fill – ATZ / CTR / RMZ / TMZ\n")
            append("Dataset build: ${airspaceRepository.datasetDate ?: "not loaded"}\n\n")
            append("Open data attribution\n")
            append("• HM Land Registry INSPIRE (OGL v3.0)\n")
            append("• Ordnance Survey polygon geometry (OGL v3.0)\n")
            append("• North Lincolnshire Council PROW via ROWMaps (OGL v3.0)\n")
            append("• © OpenStreetMap contributors (ODbL 1.0)\n")
            append("• NATS UK AIS UAS Restriction Zones / live PIB NOTAMs\n")
            append("• OpenAIP (CC BY-NC 4.0)\n")
            append("• Open-Meteo (CC BY 4.0)\n")
            append("• Satellite imagery: Esri, Maxar, Earthstar Geographics\n\n")
            append(
                "This information is subject to Crown copyright and database " +
                    "rights 2026 and is reproduced with the permission of HM Land " +
                    "Registry.\n\n"
            )
            append(
                "The polygons (including the associated geometry, namely x, y " +
                    "co-ordinates) are subject to Crown copyright and database " +
                    "rights 2026 Ordnance Survey AC0000851063.\n\n"
            )
            append(
                "Contains public sector information licensed under the Open " +
                    "Government Licence v3.0.\n\n"
            )
            append(
                "Data used comes from openAIP and is licensed under the Creative " +
                    "Commons Attribution-NonCommercial 4.0 International License. " +
                    "Visit https://www.openaip.net and contribute to better " +
                    "aviation data, free for everyone to use and share.\n\n"
            )
            append(
                "© OpenStreetMap contributors. Data available under the Open " +
                    "Database License (ODbL).\n\n"
            )
            append(
                "NATS UK AIS UAS Flight Restrictions dataset: for aviation use " +
                    "only, not for resale."
            )
        }
        AlertDialog.Builder(this)
            .setTitle("Map key")
            .setMessage(message)
            .setPositiveButton("Close", null)
            .setNeutralButton("Drone & Access Guide") { _, _ ->
                GuideDialog.show(this)
            }
            .show()
    }

    // ------------------------------------------------------------------
    // Menu, search, council packs and deep links
    // ------------------------------------------------------------------
    private fun showMainMenu() {
        val popup = PopupMenu(this, btnMenu)
        popup.menu.add(0, MENU_COUNCIL_PACKS, 0, "Council Packs")
        popup.menu.add(0, MENU_SAVED_SPOTS, 1, "Saved Spots")
        popup.menu.add(0, MENU_GUIDE, 2, "UK Drone & Access Guide")
        popup.menu.add(0, MENU_LEGEND, 3, "Map Key / Legend")
        popup.menu.add(0, MENU_MORE_TOOLS, 4, "More tools (coming soon)").isEnabled = false
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_COUNCIL_PACKS -> {
                    showCouncilPacksDialog()
                    true
                }
                MENU_SAVED_SPOTS -> {
                    showSavedSpotsList()
                    true
                }
                MENU_GUIDE -> {
                    GuideDialog.show(this)
                    true
                }
                MENU_LEGEND -> {
                    showLegend()
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun showCouncilPacksDialog() {
        scope.launch {
            val packs = repository.listPacks(this@MainActivity)
            val container = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(8), dp(20), dp(4))
            }
            if (packs.isEmpty()) {
                container.addView(TextView(this@MainActivity).apply {
                    text = "No council packs found."
                    setTextColor(Color.DKGRAY)
                })
            }
            packs.forEach { pack ->
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
                val check = CheckBox(this@MainActivity).apply {
                    text = "${pack.name}\n${formatPackSize(pack.sizeBytes)}"
                    textSize = 13f
                    isChecked = pack.enabled
                    setOnCheckedChangeListener { _, checked ->
                        scope.launch {
                            repository.setPackEnabled(this@MainActivity, pack.id, checked)
                            refreshAfterPackChange()
                        }
                    }
                }
                row.addView(
                    check,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                )
                if (!pack.isBundled) {
                    row.addView(TextView(this@MainActivity).apply {
                        text = "Delete"
                        textSize = 13f
                        setTextColor(Color.parseColor("#EF5350"))
                        setPadding(dp(12), dp(8), dp(12), dp(8))
                        isClickable = true
                        setOnClickListener { confirmDeletePack(pack.id, pack.name) }
                    })
                }
                container.addView(row)
            }

            packsDialog?.dismiss()
            packsDialog = AlertDialog.Builder(this@MainActivity)
                .setTitle("Council Packs")
                .setView(ScrollView(this@MainActivity).apply { addView(container) })
                .setPositiveButton("Import .db Pack") { _, _ ->
                    packImportLauncher.launch(arrayOf("*/*"))
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    private fun confirmDeletePack(id: String, name: String) {
        AlertDialog.Builder(this)
            .setMessage("Delete imported pack \"$name\"? The .db file is removed.")
            .setPositiveButton("Delete") { _, _ ->
                scope.launch {
                    val deleted = repository.deletePack(this@MainActivity, id)
                    toast(if (deleted) "Deleted $name" else "Could not delete $name")
                    refreshAfterPackChange()
                    showCouncilPacksDialog()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun importCouncilPack(uri: Uri) {
        scope.launch {
            statusBanner.setBackgroundColor(NEUTRAL_COLOR)
            statusBanner.text = "Importing council pack..."
            val result = repository.importPack(this@MainActivity, uri)
            toast(result.message)
            if (result.success) {
                refreshAfterPackChange()
                showCouncilPacksDialog()
            }
        }
    }

    private fun refreshAfterPackChange() {
        databaseReady = repository.isReady
        refreshViewportLayers()
        val lat = lastCheckLat
        val lon = lastCheckLon
        if (lat != null && lon != null) {
            runCheck(lat, lon, lastCheckAccuracy, lastCheckWasTap)
        } else {
            lastLocation?.let {
                runCheck(it.latitude, it.longitude, it.accuracy, isTap = false)
            }
        }
    }

    private fun formatPackSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(
            java.util.Locale.UK, "%.1f MB", bytes / (1024.0 * 1024.0)
        )
        bytes >= 1024L -> String.format(
            java.util.Locale.UK, "%.0f KB", bytes / 1024.0
        )
        else -> "$bytes B"
    }

    // ------------------------------------------------------------------
    // Search
    // ------------------------------------------------------------------
    private fun submitSearch() {
        val query = searchInput.text.toString().trim()
        if (query.isEmpty()) {
            toast("Type a postcode or place")
            return
        }
        hideKeyboard()
        searchInput.clearFocus()
        statusBanner.setBackgroundColor(NEUTRAL_COLOR)
        statusBanner.text = "Searching for \"$query\"..."
        scope.launch {
            val results = searchRepository.search(query)
            when {
                results.isEmpty() -> {
                    statusBanner.text = "No results for \"$query\""
                    toast("No results for \"$query\"")
                }
                results.size == 1 -> goToSearchResult(results[0])
                else -> showSearchChoices(query, results)
            }
        }
    }

    private fun showSearchChoices(query: String, results: List<SearchResult>) {
        val labels = results.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(query)
            .setItems(labels) { _, which -> goToSearchResult(results[which]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun goToSearchResult(result: SearchResult) {
        val target = LatLng(result.lat, result.lon)
        mapLibreMap?.animateCamera(
            CameraUpdateFactory.newLatLngZoom(target, 17.0),
            900
        )
        enterTapMode(target)
    }

    // ------------------------------------------------------------------
    // Deep links for a tapped coordinate
    // ------------------------------------------------------------------
    private fun openStreetView() {
        val (lat, lon) = currentCoordinates() ?: return
        val streetView = Uri.parse("google.streetview:cbll=$lat,$lon")
        try {
            startActivity(Intent(Intent.ACTION_VIEW, streetView))
        } catch (e: Exception) {
            openUrl("https://www.google.com/maps/@?api=1&map_action=pano&viewpoint=$lat,$lon")
        }
    }

    private fun openFindMyStreet() {
        val (lat, lon) = currentCoordinates() ?: return
        copyToClipboard("$lat, $lon")
        toast("Coords copied — search on FindMyStreet")
        openUrl("https://www.findmystreet.co.uk/map")
    }

    /**
     * Council Adopted Highways GIS, centred on the checked spot. iShare takes
     * National Grid metres (starteasting/startnorthing) and a startzoom that is
     * the map width in metres, so the GPS point is converted first.
     */
    private fun openCouncilMap() {
        val (lat, lon) = currentCoordinates() ?: return
        val (easting, northing) = OsgbConverter.latLonToOsgb(lat, lon)
        copyToClipboard("$easting, $northing")
        toast("Easting, Northing copied — Adopted Highways opens at this spot")
        openUrl(
            "$COUNCIL_MAP_URL&starteasting=$easting&startnorthing=$northing" +
                "&startzoom=$COUNCIL_MAP_ZOOM"
        )
    }

    private fun openLandRegistry() {
        val boundary = lastBoundaryResult
        val inspireId = boundary?.inspireId
        if (boundary?.isInside == true && !inspireId.isNullOrBlank()) {
            copyToClipboard(inspireId)
            toast("INSPIRE ID $inspireId copied")
        }
        openUrl("https://search-property-information.service.gov.uk/")
    }

    private fun copyCoordinates() {
        val (lat, lon) = currentCoordinates() ?: return
        copyToClipboard("$lat, $lon")
        toast("Coords copied")
    }

    private fun currentCoordinates(): Pair<Double, Double>? {
        if (isCrosshairMode) {
            mapLibreMap?.cameraPosition?.target?.let {
                return it.latitude to it.longitude
            }
        }
        val lat = lastCheckLat ?: return null
        val lon = lastCheckLon ?: return null
        return lat to lon
    }

    private fun copyToClipboard(text: String) {
        val manager = getSystemService(ClipboardManager::class.java) ?: return
        manager.setPrimaryClip(ClipData.newPlainText("BoundaryChecker", text))
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            toast("No app available to open this link")
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun hideKeyboard() {
        val manager = getSystemService(InputMethodManager::class.java) ?: return
        manager.hideSoftInputFromWindow(searchInput.windowToken, 0)
    }

    // ------------------------------------------------------------------
    // Location + blue dot
    // ------------------------------------------------------------------
    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

    private fun ensureLocationPermission() {
        if (!hasLocationPermission()) {
            locationPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun tryEnableBlueDot() {
        val map = mapLibreMap ?: return
        val style = loadedStyle ?: return
        if (!hasLocationPermission()) return

        map.locationComponent.apply {
            if (!isLocationComponentActivated) {
                activateLocationComponent(
                    LocationComponentActivationOptions.builder(this@MainActivity, style).build()
                )
            }
            isLocationComponentEnabled = true
            renderMode = RenderMode.COMPASS
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        if (!hasLocationPermission() || isReceivingLocationUpdates) return
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 2000L)
            .setMinUpdateIntervalMillis(1000L)
            .build()
        fusedLocationClient.requestLocationUpdates(request, locationCallback, Looper.getMainLooper())
        isReceivingLocationUpdates = true
    }

    private fun stopLocationUpdates() {
        if (!isReceivingLocationUpdates) return
        fusedLocationClient.removeLocationUpdates(locationCallback)
        isReceivingLocationUpdates = false
    }

    private fun centerOnUserIfNeeded() {
        if (hasCenteredOnUser) return
        val map = mapLibreMap ?: return
        // The camera target is only honoured once a style is loaded
        if (loadedStyle == null) return
        val location = lastLocation ?: return
        map.cameraPosition = CameraPosition.Builder()
            .target(LatLng(location.latitude, location.longitude))
            .zoom(16.0)
            .build()
        hasCenteredOnUser = true
    }

    private fun recenterOnGps() {
        val location = lastLocation ?: return
        if (isCrosshairMode) exitCrosshairUi()
        checkJob?.cancel()
        isInspectingTap = false
        actionRow.visibility = View.GONE
        clearTapMarker()
        showSelectedPlot(null)
        mapLibreMap?.animateCamera(
            CameraUpdateFactory.newLatLngZoom(
                LatLng(location.latitude, location.longitude),
                17.0
            ),
            700
        )
        hasCenteredOnUser = true
        runCheck(location.latitude, location.longitude, location.accuracy, isTap = false)
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------
    override fun onStart() {
        super.onStart()
        mapView.onStart()
        if (hasLocationPermission()) startLocationUpdates()
    }

    override fun onResume() {
        super.onResume()
        mapView.onResume()
    }

    override fun onPause() {
        super.onPause()
        mapView.onPause()
    }

    override fun onStop() {
        super.onStop()
        stopLocationUpdates()
        mapView.onStop()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        mapView.onLowMemory()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        savedSpotsRepository.close()
        mapView.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        mapView.onSaveInstanceState(outState)
    }

    companion object {
        private const val PREFS_NAME = "layer_prefs"
        private const val PREF_LAYER_MODE = "layer_mode"
        private const val PREF_POWER = "layer_power"
        private const val PREF_AIR = "layer_air"
        private const val PREF_SAT = "layer_sat"

        private const val MENU_COUNCIL_PACKS = 1
        private const val MENU_SAVED_SPOTS = 2
        private const val MENU_GUIDE = 3
        private const val MENU_LEGEND = 4
        private const val MENU_MORE_TOOLS = 5

        private const val PLOTS_SOURCE = "plots-source"
        private const val AIRSPACE_SOURCE = "airspace-source"
        private const val SELECTED_SOURCE = "selected-source"
        private const val TAP_SOURCE = "tap-source"
        private const val PROW_SOURCE = "prow-source"
        private const val ADOPTED_ROADS_SOURCE = "adopted-roads-source"
        private const val PUBLIC_SPACES_SOURCE = "public-spaces-source"
        private const val OSM_SOURCE = "osm-source"
        private const val POWER_LINES_SOURCE = "power-lines-source"
        private const val POWER_NODES_SOURCE = "power-nodes-source"
        private const val NOTAM_SOURCE = "notam-source"
        private const val RINGS_SOURCE = "range-rings-source"
        private const val SAVED_SPOTS_SOURCE = "saved-spots-source"
        private val SAVED_SPOT_LAYER_IDS = arrayOf(
            "saved-spot-verified",
            "saved-spot-avoid",
            "saved-spot-recon",
            "saved-spot-labels"
        )

        private val PROW_LAYER_IDS = arrayOf(
            "prow-footpath",
            "prow-bridleway",
            "prow-byway"
        )

        private val RESTRICTED_ROAD_LAYER_IDS = arrayOf(
            "osm-private",
            "osm-restricted",
            "osm-permissive"
        )

        /** North Lincolnshire Council Adopted Highways GIS. */
        private const val COUNCIL_MAP_URL =
            "https://map.northlincs.gov.uk/mycouncil.aspx?tab=maps" +
                "&ms=nlincs_mapsources/AllMaps&Layers=Adopted_Highways"

        /** iShare startzoom is the map width in metres; 250 m is a close-up. */
        private const val COUNCIL_MAP_ZOOM = 250

        /** Adopted-road banner cutoff in metres (road centreline to the point). */
        private const val ADOPTED_ROAD_BANNER_RANGE = 12.0

        private const val SATELLITE_SOURCE = "satellite-source"
        private const val SATELLITE_LAYER = "satellite-layer"
        private const val SATELLITE_TILESET = "satellite-tileset"
        private const val SATELLITE_TILE_URL =
            "https://server.arcgisonline.com/ArcGIS/rest/services/" +
                "World_Imagery/MapServer/tile/{z}/{y}/{x}"

        private const val TOP_BAR_MARGIN_DP = 8
        private const val LAYER_BAR_MARGIN_DP = 20
        private const val CONTROLS_EXTRA_BOTTOM_DP = 12
        private const val ZOOM_PILL_MARGIN_DP = 76
        private const val RECENTER_MARGIN_DP = 16
        private const val MAP_DECOR_BOTTOM_MARGIN_DP = 6
        private const val MAP_ATTRIBUTION_LEFT_DP = 92
        private const val MAP_LOGO_LEFT_DP = 4
        private const val MAP_COMPASS_TOP_MARGIN_DP = 12
        private const val MAP_COMPASS_BANNER_GAP_DP = 8
        private const val MAP_COMPASS_RIGHT_MARGIN_DP = 12

        private val INSIDE_COLOR = Color.parseColor("#CCB71C1C")
        private val NEAR_BOUNDARY_COLOR = Color.parseColor("#CCE65100")
        private val OUTSIDE_COLOR = Color.parseColor("#CC1B5E20")
        private val PROW_COLOR = Color.parseColor("#CC00695C")
        private val PARK_COLOR = Color.parseColor("#CC2E7D32")
        private val NEUTRAL_COLOR = Color.parseColor("#CC1E1E1E")
        private val AIR_FRZ_COLOR = Color.parseColor("#CC880E4F")
        private val AIR_RESTRICTED_COLOR = Color.parseColor("#CCBF360C")
        private val AIR_ATZ_COLOR = Color.parseColor("#CC0D47A1")
        private val AIR_NEAR_COLOR = Color.parseColor("#CCE65100")
    }
}
