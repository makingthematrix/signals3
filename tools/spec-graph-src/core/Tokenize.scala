package tools.core

import scala.collection.mutable
import scala.util.matching.Regex

/** A token of the search index: its stemmed term, its surface, its offsets, and whether it joins pieces. */
final case class Token(term: String, surface: String, start: Int, end: Int, joined: Boolean)

/**
 * The tokenizer - a port of `tools/core/tokenize.ts` of makingthematrix.github.io.
 *
 * Text is chunked into words of Unicode letters and numbers, split on `_`/`-` and on camel-case
 * boundaries; a chunk of several pieces also yields a joined token. Surfaces are folded
 * (lowercased, accents stripped, final sigma unified) and stemmed with the original's simplified
 * Porter stemmer. Stopwords and surfaces shorter than two characters are dropped.
 *
 * Java's `trim` and `\s` are narrower than JavaScript's, so the JS whitespace set is defined here
 * and used wherever the original trims or matches `\s`.
 */
object Tokenize {

  val Stopwords: Set[String] = Set(
    "a", "an", "and", "any", "are", "as", "at", "be", "been", "being", "both", "but", "by",
    "can", "could", "did", "do", "does", "each", "for", "from", "had", "has", "have", "he",
    "her", "his", "how", "if", "in", "into", "is", "it", "its", "me", "my", "no", "nor", "not",
    "of", "on", "onto", "or", "our", "she", "so", "such", "than", "that", "the", "their", "them",
    "then", "there", "these", "they", "this", "those", "to", "too", "us", "very", "was", "we",
    "were", "what", "when", "where", "which", "while", "who", "whom", "why", "will", "with",
    "would", "you", "your"
  )

  private val Word = "[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N}]*"
  private val Chunk = new Regex(s"$Word(?:[_-]$Word)*")
  private val Camel = new Regex("[\\p{Ll}\\p{N}]\\p{Lu}|\\p{Lu}\\p{Lu}\\p{Ll}")
  private val CamelBoundary = new Regex("(?<=[\\p{Ll}\\p{N}])(?=\\p{Lu})|(?<=\\p{Lu})(?=\\p{Lu}\\p{Ll})")
  private val NonWord = new Regex("[^\\p{L}\\p{M}\\p{N}]+")
  private val AsciiWord = new Regex("^[a-z]+$")
  private val MinTokenLength = 2

  /** The whitespace JavaScript's `trim` and `\s` recognize - broader than Java's defaults. */
  private val JsSpace: Set[Char] =
    Set(
      '\u0009', '\u000a', '\u000b', '\u000c', '\u000d', '\u0020', '\u00a0', '\u1680', '\u2028',
      '\u2029', '\u202f', '\u205f', '\u3000', '\ufeff'
    ) ++ ('\u2000' to '\u200a')

  /** A regex character class matching one JS `\s` character. */
  private[core] val JsSpaceClass: String =
    JsSpace.toList.sorted.map(ch => f"\\u${ch.toInt}%04x").mkString("[", "", "]")

  /** JS `String#trim`: strips the JS whitespace set from both ends. */
  def jsTrim(text: String): String =
    text.dropWhile(JsSpace).reverse.dropWhile(JsSpace).reverse

  /** JS `String#trimEnd`. */
  def jsTrimEnd(text: String): String =
    text.reverse.dropWhile(JsSpace).reverse

  private def isConsonant(word: String, at: Int): Boolean = {
    val char = word.charAt(at)
    if (char == 'a' || char == 'e' || char == 'i' || char == 'o' || char == 'u') false
    else if (char == 'y') at == 0 || !isConsonant(word, at - 1)
    else true
  }

  private def measure(stem: String): Int = {
    var count = 0
    var at = 0
    while (at < stem.length && isConsonant(stem, at)) at += 1
    while (at < stem.length) {
      while (at < stem.length && !isConsonant(stem, at)) at += 1
      if (at >= stem.length) return count
      while (at < stem.length && isConsonant(stem, at)) at += 1
      count += 1
    }
    count
  }

  private def hasVowel(stem: String): Boolean = {
    var at = 0
    while (at < stem.length) {
      if (!isConsonant(stem, at)) return true
      at += 1
    }
    false
  }

  private def endsDoubleConsonant(word: String): Boolean = {
    val last = word.length - 1
    last > 0 && word.charAt(last) == word.charAt(last - 1) && isConsonant(word, last)
  }

  private def endsCvc(word: String): Boolean = {
    val last = word.length - 1
    if (last < 2) false
    else {
      val char = word.charAt(last)
      isConsonant(word, last - 2) && !isConsonant(word, last - 1) && isConsonant(word, last) &&
      char != 'w' && char != 'x' && char != 'y'
    }
  }

  /** The simplified Porter stemmer of the original - ASCII lower-case words of at least 3 letters only. */
  def stem(word: String): String = {
    if (word.length < 3 || AsciiWord.findFirstIn(word).isEmpty) word
    else {
      var w = word
      if (w.endsWith("sses") || w.endsWith("ies")) w = w.dropRight(2)
      else if (w.endsWith("s") && !w.endsWith("ss") && !w.endsWith("us") && !w.endsWith("is")) w = w.dropRight(1)
      var suffixed = false
      if (w.endsWith("eed")) {
        if (measure(w.dropRight(3)) > 0) w = w.dropRight(1)
      } else if (w.endsWith("ed") && hasVowel(w.dropRight(2))) {
        w = w.dropRight(2)
        suffixed = true
      } else if (w.endsWith("ing") && hasVowel(w.dropRight(3))) {
        w = w.dropRight(3)
        suffixed = true
      }
      if (suffixed) {
        if (w.endsWith("at") || w.endsWith("bl") || w.endsWith("iz")) w = w + "e"
        else if (endsDoubleConsonant(w) && !w.endsWith("l") && !w.endsWith("s") && !w.endsWith("z")) w = w.dropRight(1)
        else if (measure(w) == 1 && endsCvc(w)) w = w + "e"
      }
      if (w.length > 2 && w.endsWith("y") && !"aeiouy".contains(w.charAt(w.length - 2))) {
        w = w.dropRight(1) + "i"
      }
      if (w.length >= 6 && w.endsWith("li") && "cdeghkmnrt".contains(w.charAt(w.length - 3))) {
        w = w.dropRight(2)
      }
      if (w.endsWith("e")) {
        val base = w.dropRight(1)
        val m = measure(base)
        if (m > 1 || (m == 1 && !endsCvc(base))) w = base
      }
      if (w.endsWith("ll") && measure(w) > 1) w = w.dropRight(1)
      w
    }
  }

  /** Folds a surface for indexing: lowercase, strip the combining accents, unify the final sigma. */
  def fold(text: String): String = {
    val lower = text.toLowerCase(java.util.Locale.ROOT)
    if (!lower.exists(ch => ch >= '\u0080' && ch <= '\uffff')) lower
    else {
      val nfd = java.text.Normalizer.normalize(lower, java.text.Normalizer.Form.NFD)
      val stripped = nfd.filterNot(ch => ch >= '\u0300' && ch <= '\u036f')
      val nfc = java.text.Normalizer.normalize(stripped, java.text.Normalizer.Form.NFC)
      nfc.replace('\u03c2', '\u03c3')
    }
  }

  /** Splits at the zero-width camel-case boundaries, as the original's `split` does. */
  private def splitAtBoundaries(text: String): List[String] = {
    val pieces = mutable.ListBuffer[String]()
    var start = 0
    for (m <- CamelBoundary.findAllMatchIn(text)) {
      pieces += text.substring(start, m.start)
      start = m.start
    }
    pieces += text.substring(start)
    pieces.toList
  }

  /** The tokens of a text, in order; a multi-piece chunk yields its joined token first. */
  def tokenize(text: String): List[Token] = {
    val tokens = mutable.ListBuffer[Token]()
    def push(surface: String, start: Int, end: Int, joined: Boolean): Unit = {
      if (surface.length >= MinTokenLength && !Stopwords.contains(surface)) {
        tokens += Token(stem(surface), surface, start, end, joined)
      }
    }
    for (m <- Chunk.findAllMatchIn(text)) {
      val chunk = m.matched
      val at = m.start
      val pieces = mutable.ListBuffer[(String, Int)]()
      var offset = at
      for (part <- chunk.split("[_-]")) {
        if (Camel.findFirstIn(part).isDefined) {
          var inner = offset
          for (piece <- splitAtBoundaries(part)) {
            pieces += ((piece, inner))
            inner += piece.length
          }
        } else {
          pieces += ((part, offset))
        }
        offset += part.length + 1
      }
      if (pieces.length > 1) {
        push(pieces.iterator.map(_._1).map(fold).mkString, at, at + chunk.length, joined = true)
      }
      for ((piece, start) <- pieces) {
        push(fold(piece), start, start + piece.length, joined = false)
      }
    }
    tokens.toList
  }

  /** The text folded and flattened to bare words separated by single spaces. */
  def flatten(text: String): String =
    jsTrim(NonWord.replaceAllIn(fold(text), " "))
}
