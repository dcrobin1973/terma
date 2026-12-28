package terma.config

import scala.collection.mutable

/** Parsed TOML value node for Terma's zero-dependency config subset. */
enum TomlValue:
  case Str(value: String)
  case IntVal(value: Long)
  case FloatVal(value: Double)
  case Bool(value: Boolean)
  case Arr(values: Vector[TomlValue])

/** Parsed TOML document mapping `[section]` names (`""` for top-level) to key-value maps. */
final case class TomlDocument(tables: Map[String, Map[String, TomlValue]]):
  def get(tableName: String, key: String): Option[TomlValue] =
    tables.get(tableName).flatMap(_.get(key))

  def table(tableName: String): Map[String, TomlValue] =
    tables.getOrElse(tableName, Map.empty)

/** Zero-dependency TOML subset parser supporting `[section]` headers, `key = value`
  * assignments (strings, ints, floats, booleans, inline/multi-line arrays), and
  * `#` comments outside quoted strings.
  */
object TomlParser:

  def parse(input: String): Either[String, TomlDocument] =
    if input == null then return Left("Config input cannot be null")
    val state = new ParserState(input)
    state.parseDocument()

  private final class ParserState(private val src: String):
    private val len = src.length
    private var pos = 0
    private var line = 1
    private var currentTable = ""
    private val tables = mutable.LinkedHashMap[String, mutable.LinkedHashMap[String, TomlValue]]()

    def parseDocument(): Either[String, TomlDocument] =
      while pos < len do
        skipHorizontalWs()
        if pos >= len then ()
        else
          val ch = src.charAt(pos)
          if ch == '\n' || ch == '\r' then consumeNewline()
          else if ch == '#' then skipComment()
          else if ch == '[' then
            parseSectionHeader() match
              case Left(err) => return Left(err)
              case Right(name) =>
                currentTable = name
                tables.getOrElseUpdate(currentTable, mutable.LinkedHashMap.empty)
          else
            parseKeyValue() match
              case Left(err) => return Left(err)
              case Right((k, v)) =>
                val tbl = tables.getOrElseUpdate(currentTable, mutable.LinkedHashMap.empty)
                tbl.put(k, v)

      val frozen = tables.iterator.map { case (k, m) => k -> m.toMap }.toMap
      Right(TomlDocument(frozen))

    private def parseSectionHeader(): Either[String, String] =
      val headerLine = line
      pos += 1 // skip '['
      skipHorizontalWs()
      if pos < len && src.charAt(pos) == '[' then
        return Left(s"Line $headerLine: array-of-tables '[[' is not supported")

      val parts = Vector.newBuilder[String]
      var needPart = true
      var done = false
      while pos < len && !done do
        skipHorizontalWs()
        if pos >= len then
          return Left(s"Line $headerLine: unterminated section header")
        val ch = src.charAt(pos)
        if ch == ']' then
          if needPart then
            return Left(s"Line $headerLine: empty section header")
          pos += 1
          done = true
        else if ch == '\n' || ch == '\r' then
          return Left(s"Line $headerLine: unterminated section header")
        else if !needPart then
          if ch == '.' then
            pos += 1
            needPart = true
          else
            return Left(s"Line $headerLine: unexpected character '$ch' in section header")
        else
          readKeySegment(headerLine) match
            case Left(err) => return Left(err)
            case Right(seg) =>
              parts += seg
              needPart = false

      if !done then return Left(s"Line $headerLine: unterminated section header")
      expectEndOfLine(headerLine).map(_ => parts.result().mkString("."))

    private def parseKeyValue(): Either[String, (String, TomlValue)] =
      val kvLine = line
      readKeySegment(kvLine) match
        case Left(err) => Left(err)
        case Right(key) =>
          skipHorizontalWs()
          if pos >= len || src.charAt(pos) != '=' then
            Left(s"Line $kvLine: expected '=' after key '$key'")
          else
            pos += 1 // skip '='
            skipHorizontalWs()
            parseValue(kvLine) match
              case Left(err) => Left(err)
              case Right(v) =>
                expectEndOfLine(kvLine).map(_ => (key, v))

    private def readKeySegment(errLine: Int): Either[String, String] =
      if pos >= len then return Left(s"Line $errLine: expected key")
      val ch = src.charAt(pos)
      if ch == '"' then parseBasicString(errLine)
      else if ch == '\'' then parseLiteralString(errLine)
      else
        val start = pos
        while pos < len && isBareKeyChar(src.charAt(pos)) do pos += 1
        if pos == start then Left(s"Line $errLine: invalid or missing key")
        else Right(src.substring(start, pos))

    private def parseValue(errLine: Int): Either[String, TomlValue] =
      if pos >= len then return Left(s"Line $errLine: expected value")
      val ch = src.charAt(pos)
      if ch == '"' then parseBasicString(errLine).map(TomlValue.Str.apply)
      else if ch == '\'' then parseLiteralString(errLine).map(TomlValue.Str.apply)
      else if ch == '[' then parseArray(errLine)
      else if ch == '\n' || ch == '\r' || ch == '#' then
        Left(s"Line $errLine: missing value after '='")
      else if ch == ',' || ch == ']' then
        Left(s"Line $errLine: unexpected '$ch'")
      else
        val start = pos
        while pos < len && !isValueStop(src.charAt(pos)) do pos += 1
        val token = src.substring(start, pos)
        parseScalarToken(token, errLine)

    private def parseArray(startLine: Int): Either[String, TomlValue.Arr] =
      pos += 1 // skip '['
      val items = Vector.newBuilder[TomlValue]
      var expectValueOrClose = true

      while pos < len do
        skipArrayTrivia()
        if pos >= len then
          return Left(s"Line $startLine: unterminated array '['")
        val ch = src.charAt(pos)
        if ch == ']' then
          pos += 1
          return Right(TomlValue.Arr(items.result()))
        else if !expectValueOrClose then
          if ch == ',' then
            pos += 1
            expectValueOrClose = true
          else
            return Left(s"Line $line: expected ',' or ']' in array")
        else
          parseValue(line) match
            case Left(err) => return Left(err)
            case Right(v) =>
              items += v
              expectValueOrClose = false

      Left(s"Line $startLine: unterminated array '['")

    private def parseBasicString(startLine: Int): Either[String, String] =
      pos += 1 // skip opening '"'
      val sb = new java.lang.StringBuilder()
      while pos < len do
        val ch = src.charAt(pos)
        if ch == '"' then
          pos += 1
          return Right(sb.toString)
        else if ch == '\n' || ch == '\r' then
          return Left(s"Line $startLine: unterminated string literal")
        else if ch == '\\' then
          pos += 1
          if pos >= len then return Left(s"Line $startLine: unterminated escape sequence")
          src.charAt(pos) match
            case '"'  => sb.append('"'); pos += 1
            case '\\' => sb.append('\\'); pos += 1
            case 'b'  => sb.append('\b'); pos += 1
            case 'f'  => sb.append('\f'); pos += 1
            case 'n'  => sb.append('\n'); pos += 1
            case 'r'  => sb.append('\r'); pos += 1
            case 't'  => sb.append('\t'); pos += 1
            case 'u'  =>
              pos += 1
              parseUnicodeEscape(4, startLine) match
                case Left(err) => return Left(err)
                case Right(cp) => sb.appendCodePoint(cp)
            case 'U' =>
              pos += 1
              parseUnicodeEscape(8, startLine) match
                case Left(err) => return Left(err)
                case Right(cp) => sb.appendCodePoint(cp)
            case other =>
              return Left(s"Line $startLine: invalid escape '\\$other'")
        else
          sb.append(ch)
          pos += 1
      Left(s"Line $startLine: unterminated string literal")

    private def parseUnicodeEscape(digits: Int, errLine: Int): Either[String, Int] =
      if pos + digits > len then
        return Left(s"Line $errLine: incomplete unicode escape")
      var cp = 0
      var i = 0
      while i < digits do
        val c = src.charAt(pos + i)
        val nibble =
          if c >= '0' && c <= '9' then c - '0'
          else if c >= 'a' && c <= 'f' then c - 'a' + 10
          else if c >= 'A' && c <= 'F' then c - 'A' + 10
          else -1
        if nibble < 0 then
          return Left(s"Line $errLine: invalid hex digit '$c' in unicode escape")
        cp = (cp << 4) | nibble
        i += 1
      pos += digits
      if !Character.isValidCodePoint(cp) || (cp >= 0xd800 && cp <= 0xdfff) then
        Left(s"Line $errLine: invalid unicode scalar value 0x${Integer.toHexString(cp)}")
      else Right(cp)

    private def parseLiteralString(startLine: Int): Either[String, String] =
      pos += 1 // skip opening '\''
      val start = pos
      while pos < len do
        val ch = src.charAt(pos)
        if ch == '\'' then
          val res = src.substring(start, pos)
          pos += 1
          return Right(res)
        else if ch == '\n' || ch == '\r' then
          return Left(s"Line $startLine: unterminated literal string")
        pos += 1
      Left(s"Line $startLine: unterminated literal string")

    private def parseScalarToken(token: String, errLine: Int): Either[String, TomlValue] =
      if token == "true" then Right(TomlValue.Bool(true))
      else if token == "false" then Right(TomlValue.Bool(false))
      else parseNumber(token, errLine)

    private def parseNumber(token: String, errLine: Int): Either[String, TomlValue] =
      val hasDotOrExp = token.indexOf('.') >= 0 || token.indexOf('e') >= 0 || token.indexOf('E') >= 0
      if hasDotOrExp then parseFloat(token, errLine)
      else parseInt(token, errLine)

    private def parseInt(token: String, errLine: Int): Either[String, TomlValue] =
      val clean = stripNumericUnderscores(token) match
        case Some(s) => s
        case None    => return Left(s"Line $errLine: invalid number '$token'")
      if clean.isEmpty then return Left(s"Line $errLine: invalid integer '$token'")
      val startIdx = if clean.charAt(0) == '+' || clean.charAt(0) == '-' then 1 else 0
      if startIdx >= clean.length then return Left(s"Line $errLine: invalid integer '$token'")
      var i = startIdx
      while i < clean.length do
        val ch = clean.charAt(i)
        if ch < '0' || ch > '9' then
          return Left(s"Line $errLine: invalid value '$token'")
        i += 1
      if clean.length - startIdx > 1 && clean.charAt(startIdx) == '0' then
        return Left(s"Line $errLine: leading zeros not allowed in '$token'")
      try Right(TomlValue.IntVal(clean.toLong))
      catch case _: NumberFormatException => Left(s"Line $errLine: integer out of range '$token'")

    private def parseFloat(token: String, errLine: Int): Either[String, TomlValue] =
      val clean = stripNumericUnderscores(token) match
        case Some(s) => s
        case None    => return Left(s"Line $errLine: invalid float '$token'")
      // Reject malformed forms like ".5", "12.", "+.5"
      val bodyStart = if clean.nonEmpty && (clean.charAt(0) == '+' || clean.charAt(0) == '-') then 1 else 0
      if bodyStart >= clean.length then return Left(s"Line $errLine: invalid float '$token'")
      val dotIdx = clean.indexOf('.')
      if dotIdx >= 0 then
        if dotIdx == bodyStart || dotIdx + 1 >= clean.length then
          return Left(s"Line $errLine: invalid float '$token'")
        val before = clean.charAt(dotIdx - 1)
        val after = clean.charAt(dotIdx + 1)
        if !isDigit(before) || !isDigit(after) then
          return Left(s"Line $errLine: invalid float '$token'")
      try
        val d = clean.toDouble
        if d.isNaN || d.isInfinite then Left(s"Line $errLine: non-finite float '$token'")
        else Right(TomlValue.FloatVal(d))
      catch case _: NumberFormatException => Left(s"Line $errLine: invalid float '$token'")

    private def stripNumericUnderscores(token: String): Option[String] =
      if token.isEmpty then return None
      val sb = new java.lang.StringBuilder(token.length)
      var prevDigit = false
      var prevUnderscore = false
      var i = 0
      while i < token.length do
        val ch = token.charAt(i)
        if ch == '_' then
          if !prevDigit || prevUnderscore then return None
          prevUnderscore = true
          prevDigit = false
        else
          if prevUnderscore && !isDigit(ch) then return None
          sb.append(ch)
          prevDigit = isDigit(ch)
          prevUnderscore = false
        i += 1
      if prevUnderscore then None else Some(sb.toString)

    private def expectEndOfLine(errLine: Int): Either[String, Unit] =
      skipHorizontalWs()
      if pos >= len then Right(())
      else
        val ch = src.charAt(pos)
        if ch == '#' then
          skipComment()
          Right(())
        else if ch == '\n' || ch == '\r' then
          consumeNewline()
          Right(())
        else
          Left(s"Line $errLine: unexpected trailing token near '${src.charAt(pos)}'")

    private def skipHorizontalWs(): Unit =
      while pos < len && (src.charAt(pos) == ' ' || src.charAt(pos) == '\t') do
        pos += 1

    private def skipArrayTrivia(): Unit =
      var running = true
      while running && pos < len do
        val ch = src.charAt(pos)
        if ch == ' ' || ch == '\t' then pos += 1
        else if ch == '\n' || ch == '\r' then consumeNewline()
        else if ch == '#' then skipComment()
        else running = false

    private def skipComment(): Unit =
      while pos < len && src.charAt(pos) != '\n' && src.charAt(pos) != '\r' do
        pos += 1
      if pos < len then consumeNewline()

    private def consumeNewline(): Unit =
      if pos < len && src.charAt(pos) == '\r' then
        pos += 1
        if pos < len && src.charAt(pos) == '\n' then pos += 1
      else if pos < len && src.charAt(pos) == '\n' then
        pos += 1
      line += 1

    private def isBareKeyChar(ch: Char): Boolean =
      (ch >= 'a' && ch <= 'z') ||
      (ch >= 'A' && ch <= 'Z') ||
      (ch >= '0' && ch <= '9') ||
      ch == '_' || ch == '-'

    private def isValueStop(ch: Char): Boolean =
      ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '#' || ch == ',' || ch == ']'

    private def isDigit(ch: Char): Boolean =
      ch >= '0' && ch <= '9'
