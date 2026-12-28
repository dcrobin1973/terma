package terma.deck

import scala.scalanative.unsafe.Ptr
import terma.config.{Config, LogoMode, Theme}
import terma.ffi.TermaAbi
import terma.vt.CharWidth

/** Pure Scala telemetry snapshot mirroring `TermaTelemetry` for headless deck rendering. */
final case class TelemetrySnapshot(
    cpuPercent: Float,
    memUsedBytes: Long,
    memTotalBytes: Long,
    tempCelsius: Float,
    uptimeSeconds: Long
)

/** Pure Scala static host info mirroring `TermaStaticSysInfo`. */
final case class StaticSysInfo(
    osName: String,
    hostName: String,
    kernel: String,
    wmName: String,
    shellName: String
)

/** Pixel rectangle reserved for the custom image logo inside `TermaDeckFrame`. */
final case class LogoSlotBounds(x: Int, y: Int, w: Int, h: Int)

/** Layout geometry computed for Layout B (pinned top deck + remaining full-width shell rows). */
final case class DeckLayout(
    visible: Boolean,
    deckHeightPx: Int,
    deckRows: Int,
    shellRows: Int,
    logoCols: Int,
    showLogo: Boolean,
    statColumns: Int
)

object DeckController:
  val DefaultDeckRows: Int = BuiltinArt.DefaultRows
  val DividerPx: Int = 1
  val LogoGapCols: Int = 2
  val DefaultImageLogoCols: Int = 10
  val MinStatColsForLogo: Int = 22
  val TwoColMinColsWithLogo: Int = 60
  val TwoColMinColsNoLogo: Int = 44

  private val SwatchCodepoint: Int = 0x2588
  private val BytesPerGiB: Double = 1024.0 * 1024.0 * 1024.0
  private val BoldBit: Int = TermaAbi.FlagBold.toInt
  private val WideLeadBit: Int = TermaAbi.FlagWideLead.toInt
  private val WideTailBit: Int = TermaAbi.FlagWideTail.toInt

  /** Formats a decimal number to 1 decimal place without `Locale`-dependent `String.format`. */
  def formatDecimal1(value: Double): String =
    if value.isNaN || value.isInfinite then "N/A"
    else
      val negative = value < 0.0
      val tenths = math.round(math.abs(value) * 10.0)
      val whole = tenths / 10L
      val frac = tenths % 10L
      val prefix = if negative && tenths > 0L then "-" else ""
      s"$prefix$whole.$frac"

  def formatPercent(cpuPercent: Float): String =
    if cpuPercent.isNaN || cpuPercent.isInfinite then "N/A"
    else
      val clamped = math.max(0.0, math.min(100.0, cpuPercent.toDouble))
      s"${formatDecimal1(clamped)}%"

  def formatRam(usedBytes: Long, totalBytes: Long): String =
    if totalBytes <= 0L then "N/A"
    else
      val usedGiB = math.max(0L, usedBytes).toDouble / BytesPerGiB
      val totalGiB = totalBytes.toDouble / BytesPerGiB
      s"${formatDecimal1(usedGiB)}/${formatDecimal1(totalGiB)} GiB"

  def formatTemp(tempCelsius: Float): String =
    if tempCelsius.isNaN || tempCelsius.isInfinite then "N/A"
    else s"${formatDecimal1(tempCelsius.toDouble)}°C"

  def formatUptime(uptimeSeconds: Long): String =
    val s = math.max(0L, uptimeSeconds)
    val days = s / 86400L
    val hours = (s % 86400L) / 3600L
    val mins = (s % 3600L) / 60L
    val secs = s % 60L
    if days > 0L then s"${days}d ${hours}h ${mins}m"
    else if hours > 0L then s"${hours}h ${mins}m"
    else if mins > 0L then s"${mins}m"
    else s"${secs}s"

  def resolveField(fieldKey: String, stats: TelemetrySnapshot, sysInfo: StaticSysInfo): (String, String) =
    val normalized = if fieldKey == null then "" else asciiLower(fieldKey.trim)
    normalized match
      case "os"     => ("OS", nonEmptyOrNA(sysInfo.osName))
      case "wm"     => ("WM", nonEmptyOrNA(sysInfo.wmName))
      case "shell"  => ("Shell", nonEmptyOrNA(sysInfo.shellName))
      case "host"   => ("Host", nonEmptyOrNA(sysInfo.hostName))
      case "kernel" => ("Kernel", nonEmptyOrNA(sysInfo.kernel))
      case "cpu"    => ("CPU", formatPercent(stats.cpuPercent))
      case "mem"    => ("RAM", formatRam(stats.memUsedBytes, stats.memTotalBytes))
      case "temp"   => ("Temp", formatTemp(stats.tempCelsius))
      case "uptime" => ("Uptime", formatUptime(stats.uptimeSeconds))
      case other    => (if other.isEmpty then "Info" else other, "N/A")

  private def nonEmptyOrNA(raw: String): String =
    if raw == null then "N/A"
    else
      val trimmed = raw.trim
      if trimmed.isEmpty then "N/A" else trimmed

  private def asciiLower(s: String): String =
    val len = s.length
    var i = 0
    while i < len do
      val ch = s.charAt(i)
      if ch >= 'A' && ch <= 'Z' then
        val sb = new java.lang.StringBuilder(len)
        sb.append(s, 0, i)
        var j = i
        while j < len do
          val c = s.charAt(j)
          sb.append(if c >= 'A' && c <= 'Z' then (c + 32).toChar else c)
          j += 1
        return sb.toString
      i += 1
    s

/** Stateful controller for Terma's Layout B live fastfetch deck and `?1049h/l` auto-hide state machine. */
final class DeckController(
    initialConfig: Config = Config.Default,
    initialLogoTexId: Int = 0,
    homeDir: String = sys.env.getOrElse("HOME", "")
):
  import DeckController.*

  private var currentConfig: Config = initialConfig
  private var currentLogoTexId: Int = initialLogoTexId
  private var altScreenActive: Boolean = false
  private var manualHidden: Boolean = false
  private var logoLines: Vector[String] = loadLogoLines(initialConfig)

  def config: Config = currentConfig

  def logoTexId: Int = currentLogoTexId

  def isAltScreenActive: Boolean = altScreenActive

  def isManualHidden: Boolean = manualHidden

  def isEffectivelyVisible: Boolean =
    currentConfig.deck.enabled &&
      !manualHidden &&
      !(altScreenActive && currentConfig.deck.autoHideTui)

  /** Updates alternate-screen (`?1049h`/`?1049l`) state; returns `true` if effective visibility changed. */
  def onAltScreenChanged(active: Boolean): Boolean =
    val prev = isEffectivelyVisible
    altScreenActive = active
    isEffectivelyVisible != prev

  /** Flips the user manual hide override (`Ctrl+Shift+D`); returns `true` if effective visibility changed. */
  def toggleManual(): Boolean =
    val prev = isEffectivelyVisible
    manualHidden = !manualHidden
    isEffectivelyVisible != prev

  /** Applies an updated config and loaded logo texture ID; returns `true` if visibility or deck layout changed. */
  def applyConfig(cfg: Config, logoTexId: Int): Boolean =
    val prevVisible = isEffectivelyVisible
    val prevDeck = currentConfig.deck
    val prevTex = currentLogoTexId

    currentConfig = cfg
    currentLogoTexId = logoTexId
    logoLines = loadLogoLines(cfg)

    val nextVisible = isEffectivelyVisible
    val layoutFieldsChanged =
      prevDeck.enabled != cfg.deck.enabled ||
        prevDeck.autoHideTui != cfg.deck.autoHideTui ||
        prevDeck.logoMode != cfg.deck.logoMode ||
        prevDeck.logoPath != cfg.deck.logoPath ||
        prevDeck.fields != cfg.deck.fields ||
        prevTex != logoTexId

    prevVisible != nextVisible || layoutFieldsChanged

  /** Computes Layout B geometry, enforcing narrow-window collapse and `shellRows >= 1` safety. */
  def computeLayout(
      winW: Int,
      winH: Int,
      cellW: Int,
      cellH: Int,
      padX: Int = 0,
      padY: Int = 0
  ): DeckLayout =
    val safeCellW = math.max(1, cellW)
    val safeCellH = math.max(1, cellH)
    val safePadX = math.max(0, padX)
    val safePadY = math.max(0, padY)
    val usableW = math.max(0, winW - 2 * safePadX)
    val cols = math.max(1, usableW / safeCellW)
    val totalShellRows = math.max(1, math.max(0, winH - 2 * safePadY) / safeCellH)

    if !isEffectivelyVisible then
      return DeckLayout(
        visible = false,
        deckHeightPx = 0,
        deckRows = 0,
        shellRows = totalShellRows,
        logoCols = 0,
        showLogo = false,
        statColumns = 1
      )

    val deckRows = DefaultDeckRows
    val deckHeightPx = deckRows * safeCellH + 2 * safePadY + DividerPx
    val remainingShellRows = (winH - deckHeightPx - 2 * safePadY) / safeCellH
    if remainingShellRows < 1 then
      return DeckLayout(
        visible = false,
        deckHeightPx = 0,
        deckRows = 0,
        shellRows = totalShellRows,
        logoCols = 0,
        showLogo = false,
        statColumns = 1
      )

    val wantsLogo = currentConfig.deck.logoMode != LogoMode.None
    val artWidth =
      if currentConfig.deck.logoMode == LogoMode.Image && currentLogoTexId != 0 then DefaultImageLogoCols
      else BuiltinArt.widthOf(activeAsciiLines)
    val candidateLogoCols = artWidth + LogoGapCols
    val showLogo = wantsLogo && (cols >= candidateLogoCols + MinStatColsForLogo)
    val logoCols = if showLogo then candidateLogoCols else 0

    val twoColThreshold = if showLogo then TwoColMinColsWithLogo else TwoColMinColsNoLogo
    val statColumns = if cols >= twoColThreshold then 2 else 1

    DeckLayout(
      visible = true,
      deckHeightPx = deckHeightPx,
      deckRows = deckRows,
      shellRows = remainingShellRows,
      logoCols = logoCols,
      showLogo = showLogo,
      statColumns = statColumns
    )

  /** Computes the pixel bounds for Zig's textured logo quad inside `TermaDeckFrame`. */
  def logoSlotBounds(
      layout: DeckLayout,
      cellW: Int,
      cellH: Int,
      padX: Int = 0,
      padY: Int = 0
  ): LogoSlotBounds =
    if !layout.visible || !layout.showLogo || currentConfig.deck.logoMode != LogoMode.Image || currentLogoTexId == 0 then
      LogoSlotBounds(0, 0, 0, 0)
    else
      val safeCellW = math.max(1, cellW)
      val safeCellH = math.max(1, cellH)
      val safePadX = math.max(0, padX)
      val safePadY = math.max(0, padY)
      val slotCols = math.max(1, layout.logoCols - LogoGapCols)
      LogoSlotBounds(safePadX, safePadY, slotCols * safeCellW, layout.deckRows * safeCellH)

  /** Renders Layout B cells into a contiguous 16-byte `TermaCell` buffer (`rows = layout.deckRows`, `cols = cols`). */
  def renderCells(
      dstPtr: Ptr[Byte],
      layout: DeckLayout,
      cols: Int,
      stats: TelemetrySnapshot,
      sysInfo: StaticSysInfo,
      theme: Theme
  ): Unit =
    if dstPtr == null || !layout.visible || layout.deckRows <= 0 || cols <= 0 then return
    val out = dstPtr.asInstanceOf[Ptr[Int]]
    val defaultFg = theme.fgRgba
    val accentFg = theme.accentRgba

    clearBuffer(out, layout.deckRows, cols, defaultFg)
    renderLogo(out, layout, cols, accentFg)
    renderFields(out, layout, cols, stats, sysInfo, accentFg, defaultFg)
    renderSwatches(out, layout, cols, theme)

  private def loadLogoLines(cfg: Config): Vector[String] =
    cfg.deck.logoMode match
      case LogoMode.Ascii => BuiltinArt.loadAsciiLogo(cfg.deck.logoPath, homeDir)
      case _              => BuiltinArt.Logo

  private def activeAsciiLines: Vector[String] =
    if currentConfig.deck.logoMode == LogoMode.Image then BuiltinArt.Logo
    else logoLines

  private def clearBuffer(out: Ptr[Int], rows: Int, cols: Int, defaultFg: Int): Unit =
    val total = rows * cols
    var i = 0
    while i < total do
      val base = i * 4
      out(base) = 0
      out(base + 1) = defaultFg
      out(base + 2) = 0
      out(base + 3) = 0
      i += 1

  private def renderLogo(out: Ptr[Int], layout: DeckLayout, cols: Int, accentFg: Int): Unit =
    if !layout.showLogo || layout.logoCols <= 0 then return
    // Image mode with loaded texture leaves logoCols blank so Zig draws the textured quad.
    if currentConfig.deck.logoMode == LogoMode.Image && currentLogoTexId != 0 then return

    val lines = activeAsciiLines
    val artEndCol = math.min(cols, math.max(0, layout.logoCols - LogoGapCols))
    val maxRows = math.min(layout.deckRows, lines.length)
    var r = 0
    while r < maxRows do
      writeText(out, r, cols, 0, artEndCol, lines(r), accentFg, 0, BoldBit)
      r += 1

  private def renderFields(
      out: Ptr[Int],
      layout: DeckLayout,
      cols: Int,
      stats: TelemetrySnapshot,
      sysInfo: StaticSysInfo,
      accentFg: Int,
      defaultFg: Int
  ): Unit =
    val contentStart = layout.logoCols
    val contentCols = cols - contentStart
    if contentCols <= 0 then return

    val fields = currentConfig.deck.fields
    val infoRows = math.min(4, layout.deckRows)

    if layout.statColumns >= 2 && contentCols >= 4 then
      val colGap = 2
      val col1Width = (contentCols - colGap) / 2
      val col1End = contentStart + col1Width
      val col2Start = col1End + colGap
      val col2End = cols

      var r = 0
      while r < infoRows do
        if r < fields.length then
          val (label, value) = resolveField(fields(r), stats, sysInfo)
          writeKeyValue(out, r, cols, contentStart, col1End, label, value, accentFg, defaultFg)
        val rightIdx = infoRows + r
        if rightIdx < fields.length then
          val (label, value) = resolveField(fields(rightIdx), stats, sysInfo)
          writeKeyValue(out, r, cols, col2Start, col2End, label, value, accentFg, defaultFg)
        r += 1
    else
      var r = 0
      while r < infoRows do
        if r < fields.length then
          val (label, value) = resolveField(fields(r), stats, sysInfo)
          writeKeyValue(out, r, cols, contentStart, cols, label, value, accentFg, defaultFg)
        r += 1

  private def renderSwatches(out: Ptr[Int], layout: DeckLayout, cols: Int, theme: Theme): Unit =
    if layout.deckRows <= 0 then return
    val row = layout.deckRows - 1
    val startCol = layout.logoCols
    val avail = cols - startCol
    if avail <= 0 then return

    val pal = theme.fullPalette256
    val (count, blockWidth) =
      if avail >= 32 then (16, 2)
      else if avail >= 16 then (16, 1)
      else if avail >= 8 then (8, 1)
      else (avail, 1)

    var c = startCol
    var i = 0
    while i < count && c + blockWidth <= cols do
      val rgba = pal(i)
      var b = 0
      while b < blockWidth do
        setCell(out, row, c + b, cols, SwatchCodepoint, rgba, rgba, 0)
        b += 1
      c += blockWidth
      i += 1

  private def writeKeyValue(
      out: Ptr[Int],
      row: Int,
      totalCols: Int,
      startCol: Int,
      endColExclusive: Int,
      label: String,
      value: String,
      accentFg: Int,
      defaultFg: Int
  ): Unit =
    val afterLabel = writeText(out, row, totalCols, startCol, endColExclusive, s"$label: ", accentFg, 0, BoldBit)
    if afterLabel < endColExclusive then
      writeText(out, row, totalCols, afterLabel, endColExclusive, value, defaultFg, 0, 0)

  private def writeText(
      out: Ptr[Int],
      row: Int,
      totalCols: Int,
      startCol: Int,
      endColExclusive: Int,
      text: String,
      fgRgba: Int,
      bgRgba: Int,
      flags: Int
  ): Int =
    if row < 0 || startCol >= endColExclusive then return startCol
    var col = startCol
    var i = 0
    while i < text.length && col < endColExclusive do
      val cp = text.codePointAt(i)
      i += Character.charCount(cp)
      val w = CharWidth.width(cp)
      if w == 2 then
        if col + 2 <= endColExclusive then
          setCell(out, row, col, totalCols, cp, fgRgba, bgRgba, flags | WideLeadBit)
          setCell(out, row, col + 1, totalCols, 0, fgRgba, bgRgba, flags | WideTailBit)
          col += 2
        else
          col = endColExclusive
      else if w == 1 then
        setCell(out, row, col, totalCols, cp, fgRgba, bgRgba, flags)
        col += 1
    col

  private inline def setCell(
      out: Ptr[Int],
      row: Int,
      col: Int,
      totalCols: Int,
      cp: Int,
      fgRgba: Int,
      bgRgba: Int,
      flags: Int
  ): Unit =
    val base = (row * totalCols + col) * 4
    out(base) = cp
    out(base + 1) = fgRgba
    out(base + 2) = bgRgba
    out(base + 3) = flags
