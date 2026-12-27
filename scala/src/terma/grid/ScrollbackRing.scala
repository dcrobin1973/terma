package terma.grid

/** Pre-allocated `O(1)` circular scrollback buffer.
  *
  * Logical index `0` is the oldest retained row; `size - 1` is the newest row.
  * Pushing past `maxLines` overwrites the oldest slot in place with zero allocation.
  */
final class ScrollbackRing(val maxLines: Int, initialCols: Int):
  private val capacity: Int = if maxLines < 0 then 0 else maxLines
  private var currentCols: Int = if initialCols < 1 then 1 else initialCols
  private var buffer: Array[GridRow] =
    if capacity == 0 then Array.empty[GridRow]
    else Array.tabulate(capacity)(_ => new GridRow(currentCols))
  private val zeroScratch: GridRow = new GridRow(currentCols)
  private var head: Int = 0
  private var count: Int = 0

  def size: Int = count

  def cols: Int = currentCols

  /** Advances the ring head in `O(1)`, clears the target row, and returns it.
    *
    * When `maxLines == 0`, returns a reusable scratch row without storing it.
    */
  def pushRow(): GridRow =
    if capacity == 0 then
      zeroScratch.clear()
      zeroScratch
    else
      val slot =
        if count < capacity then
          val raw = head + count
          count += 1
          if raw >= capacity then raw - capacity else raw
        else
          val evicted = head
          head += 1
          if head == capacity then head = 0
          evicted
      val row = buffer(slot)
      row.clear()
      row

  def pushCopy(src: GridRow): Unit =
    if capacity > 0 then
      pushRow().copyFrom(src)

  /** Copies the newest row into `dst` and removes it from the ring in `O(1)`. */
  def popNewestInto(dst: GridRow): Boolean =
    if count == 0 then false
    else
      count -= 1
      val raw = head + count
      val slot = if raw >= capacity then raw - capacity else raw
      dst.copyFrom(buffer(slot))
      true

  def getRow(logicalIdx: Int): GridRow =
    if logicalIdx < 0 || logicalIdx >= count then
      throw new IndexOutOfBoundsException(s"Scrollback logicalIdx $logicalIdx out of range [0, $count)")
    val raw = head + logicalIdx
    val slot = if raw >= capacity then raw - capacity else raw
    buffer(slot)

  def clear(): Unit =
    head = 0
    count = 0

  /** Reflows stored scrollback rows to `newCols` and updates `trackedPoints` in place.
    *
    * If wrapping increases row count beyond `maxLines`, the oldest excess rows are
    * dropped and tracked point row indices are shifted down and clamped accordingly.
    */
  def reflowTo(newCols: Int, trackedPoints: Array[GridPoint]): Unit =
    val targetCols = if newCols < 1 then 1 else newCols
    val ptCount = if trackedPoints == null then 0 else trackedPoints.length
    if capacity == 0 then
      currentCols = targetCols
      var i = 0
      while i < ptCount do
        trackedPoints(i) = GridPoint(0, 0)
        i += 1
      return

    if count == 0 then
      if targetCols != currentCols then
        currentCols = targetCols
        buffer = Array.tabulate(capacity)(_ => new GridRow(currentCols))
      var i = 0
      while i < ptCount do
        trackedPoints(i) = GridPoint(0, 0)
        i += 1
      return

    val snapshot = snapshotRows()
    val res = Reflow.reflow(snapshot, targetCols, trackedPoints)
    val dropped = replaceFrom(targetCols, res.rows, 0, res.rows.length)
    var i = 0
    while i < ptCount do
      val p = res.remappedPoints(i)
      val r = p.row - dropped
      if r < 0 then
        trackedPoints(i) = GridPoint(0, 0)
      else
        val maxR = math.max(0, count - 1)
        val clampedR = if r > maxR then maxR else r
        trackedPoints(i) = GridPoint(clampedR, p.col)
      i += 1

  private[grid] def snapshotRows(): Array[GridRow] =
    val out = new Array[GridRow](count)
    var i = 0
    while i < count do
      out(i) = getRow(i)
      i += 1
    out

  /** Replaces ring contents with rows `src(startIdx until startIdx + length)`,
    * keeping at most the newest `capacity` rows. Returns how many leading rows were dropped.
    */
  private[grid] def replaceFrom(newCols: Int, src: Array[GridRow], startIdx: Int, length: Int): Int =
    val targetCols = if newCols < 1 then 1 else newCols
    currentCols = targetCols
    if capacity == 0 then
      head = 0
      count = 0
      return math.max(0, length)

    val safeLen = math.max(0, math.min(length, src.length - startIdx))
    val dropped = if safeLen > capacity then safeLen - capacity else 0
    val keep = safeLen - dropped
    val newBuf = new Array[GridRow](capacity)
    var i = 0
    while i < keep do
      val r = src(startIdx + dropped + i)
      newBuf(i) = if r.cols == targetCols then r else resizedCopy(r, targetCols)
      i += 1
    while i < capacity do
      newBuf(i) = new GridRow(targetCols)
      i += 1
    buffer = newBuf
    head = 0
    count = keep
    dropped

  private def resizedCopy(src: GridRow, targetCols: Int): GridRow =
    val dst = new GridRow(targetCols)
    dst.copyFrom(src)
    dst
