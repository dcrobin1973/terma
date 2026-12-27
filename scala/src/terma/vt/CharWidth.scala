package terma.vt

/** Terminal display cell width classifier for Unicode codepoints.
  *
  * Returns:
  *   - `0` for control characters, variation selectors (`U+FE00..U+FE0F`,
  *     `U+E0100..U+E01EF`), zero-width joiners/format controls, and combining marks
  *   - `2` for East Asian Wide / Fullwidth characters (including CJK & Hangul)
  *   - `1` for normal characters and Nerd Font Private Use Area codepoints
  */
object CharWidth:

  def width(cp: Int): Int =
    if cp >= 0x20 && cp < 0x7F then 1
    else if isZeroWidth(cp) then 0
    else if isWide(cp) then 2
    else 1

  private def isZeroWidth(cp: Int): Boolean =
    if cp < 0 || cp > 0x10FFFF then true
    else if cp < 0x20 || (cp >= 0x7F && cp < 0xA0) then true
    else if cp == 0x00AD then true
    else if cp >= 0x0300 && cp <= 0x036F then true // Combining Diacritical Marks
    else if cp >= 0x0483 && cp <= 0x0489 then true // Cyrillic combining
    else if (cp >= 0x0591 && cp <= 0x05BD) || cp == 0x05BF ||
      (cp >= 0x05C1 && cp <= 0x05C2) || (cp >= 0x05C4 && cp <= 0x05C5) ||
      cp == 0x05C7
    then true // Hebrew
    else if (cp >= 0x0610 && cp <= 0x061A) || cp == 0x061C ||
      (cp >= 0x064B && cp <= 0x065F) || cp == 0x0670 ||
      (cp >= 0x06D6 && cp <= 0x06DC) || (cp >= 0x06DF && cp <= 0x06E4) ||
      (cp >= 0x06E7 && cp <= 0x06E8) || (cp >= 0x06EA && cp <= 0x06ED)
    then true // Arabic
    else if cp == 0x0711 || (cp >= 0x0730 && cp <= 0x074A) ||
      (cp >= 0x07A6 && cp <= 0x07B0) || (cp >= 0x07EB && cp <= 0x07F3) ||
      cp == 0x07FD
    then true // Syriac / Thaana / NKo
    else if (cp >= 0x0816 && cp <= 0x0819) || (cp >= 0x081B && cp <= 0x0823) ||
      (cp >= 0x0825 && cp <= 0x0827) || (cp >= 0x0829 && cp <= 0x082D) ||
      (cp >= 0x0859 && cp <= 0x085B) || (cp >= 0x0898 && cp <= 0x089F) ||
      (cp >= 0x08CA && cp <= 0x08E1) || (cp >= 0x08E3 && cp <= 0x0902)
    then true
    else if cp == 0x093A || cp == 0x093C || (cp >= 0x0941 && cp <= 0x0948) ||
      cp == 0x094D || (cp >= 0x0951 && cp <= 0x0957) ||
      (cp >= 0x0962 && cp <= 0x0963)
    then true // Devanagari
    else if cp == 0x0981 || cp == 0x09BC || (cp >= 0x09C1 && cp <= 0x09C4) ||
      cp == 0x09CD || (cp >= 0x09E2 && cp <= 0x09E3) || cp == 0x09FE
    then true // Bengali
    else if cp == 0x0E31 || (cp >= 0x0E34 && cp <= 0x0E3A) ||
      (cp >= 0x0E47 && cp <= 0x0E4E)
    then true // Thai
    else if cp >= 0x1160 && cp <= 0x11FF then true // Hangul Jamo medial/final
    else if cp >= 0x1AB0 && cp <= 0x1AFF then true // Combining Extended
    else if cp >= 0x1DC0 && cp <= 0x1DFF then true // Combining Supplement
    else if cp >= 0x200B && cp <= 0x200F then true // ZWSP, ZWNJ, ZWJ, LRM, RLM
    else if cp >= 0x202A && cp <= 0x202E then true // Bidi embedding/override
    else if cp >= 0x2060 && cp <= 0x206F then true // Word joiner, invisible ops, isolates
    else if cp >= 0x20D0 && cp <= 0x20FF then true // Combining for Symbols
    else if (cp >= 0x302A && cp <= 0x302D) || (cp >= 0x3099 && cp <= 0x309A)
    then true // CJK/Kana combining marks (checked before isWide)
    else if cp >= 0xD800 && cp <= 0xDFFF then true // Surrogates
    else if cp >= 0xFE00 && cp <= 0xFE0F then true // Variation Selectors (incl. FE0E/FE0F)
    else if cp >= 0xFE20 && cp <= 0xFE2F then true // Combining Half Marks
    else if cp == 0xFEFF then true // BOM / ZWNBSP
    else if cp >= 0xFFF9 && cp <= 0xFFFB then true // Interlinear annotation controls
    else if cp >= 0xE0100 && cp <= 0xE01EF then true // Variation Selectors Supplement
    else false

  private def isWide(cp: Int): Boolean =
    if cp < 0x1100 then false
    else if cp <= 0x115F then true // Hangul Jamo leading consonants
    else if cp == 0x231A || cp == 0x231B || cp == 0x2329 || cp == 0x232A ||
      (cp >= 0x23E9 && cp <= 0x23EC) || cp == 0x23F0 || cp == 0x23F3
    then true
    else if (cp >= 0x25FD && cp <= 0x25FE) || (cp >= 0x2614 && cp <= 0x2615) ||
      (cp >= 0x2648 && cp <= 0x2653) || cp == 0x267F || cp == 0x2693 ||
      cp == 0x26A1 || (cp >= 0x26AA && cp <= 0x26AB) ||
      (cp >= 0x26BD && cp <= 0x26BE) || (cp >= 0x26C4 && cp <= 0x26C5) ||
      cp == 0x26CE || cp == 0x26D4 || cp == 0x26EA ||
      (cp >= 0x26F2 && cp <= 0x26F3) || cp == 0x26F5 || cp == 0x26FA ||
      cp == 0x26FD
    then true
    else if cp == 0x2705 || (cp >= 0x270A && cp <= 0x270B) || cp == 0x2728 ||
      cp == 0x274C || cp == 0x274E || (cp >= 0x2753 && cp <= 0x2755) ||
      cp == 0x2757 || (cp >= 0x2795 && cp <= 0x2797) || cp == 0x27B0 ||
      cp == 0x27BF || (cp >= 0x2B1B && cp <= 0x2B1C) || cp == 0x2B50 ||
      cp == 0x2B55
    then true
    else if cp >= 0x2E80 && cp <= 0x303E then true // CJK Radicals / Punctuation (excl. 303F)
    else if cp >= 0x3040 && cp <= 0xA4CF then true // Kana, CJK Unified, Ext-A, Yi
    else if cp >= 0xA960 && cp <= 0xA97C then true // Hangul Jamo Extended-A
    else if cp >= 0xAC00 && cp <= 0xD7A3 then true // Hangul Syllables
    else if cp >= 0xF900 && cp <= 0xFAFF then true // CJK Compatibility Ideographs
    else if cp >= 0xFE10 && cp <= 0xFE19 then true // Vertical forms
    else if cp >= 0xFE30 && cp <= 0xFE6F then true // CJK Compat & Small Form Variants
    else if cp >= 0xFF00 && cp <= 0xFF60 then true // Fullwidth Forms
    else if cp >= 0xFFE0 && cp <= 0xFFE6 then true // Fullwidth Signs
    else if (cp >= 0x16FE0 && cp <= 0x16FE4) || (cp >= 0x16FF0 && cp <= 0x16FF1)
    then true
    else if (cp >= 0x17000 && cp <= 0x187F7) || (cp >= 0x18800 && cp <= 0x18CD5) ||
      (cp >= 0x18D00 && cp <= 0x18D08)
    then true
    else if (cp >= 0x1B000 && cp <= 0x1B122) || cp == 0x1B132 ||
      (cp >= 0x1B150 && cp <= 0x1B152) || cp == 0x1B155 ||
      (cp >= 0x1B164 && cp <= 0x1B167) || (cp >= 0x1B170 && cp <= 0x1B2FB)
    then true
    else if cp == 0x1F004 || cp == 0x1F0CF || cp == 0x1F18E ||
      (cp >= 0x1F191 && cp <= 0x1F19A)
    then true
    else if (cp >= 0x1F200 && cp <= 0x1F202) || (cp >= 0x1F210 && cp <= 0x1F23B) ||
      (cp >= 0x1F240 && cp <= 0x1F248) || (cp >= 0x1F250 && cp <= 0x1F251) ||
      (cp >= 0x1F260 && cp <= 0x1F265)
    then true
    else if (cp >= 0x1F300 && cp <= 0x1F64F) || (cp >= 0x1F680 && cp <= 0x1F6FF) ||
      (cp >= 0x1F900 && cp <= 0x1F9FF) || (cp >= 0x1FA70 && cp <= 0x1FAFF)
    then true
    else if (cp >= 0x20000 && cp <= 0x2FFFD) || (cp >= 0x30000 && cp <= 0x3FFFD)
    then true // CJK Extensions B-I
    else false
