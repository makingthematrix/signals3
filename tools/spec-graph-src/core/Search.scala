package tools.core

import scala.collection.mutable
import scala.util.matching.Regex

/** A half-open text range in UTF-16 offsets, as the original tracks them. */
final case class TextRange(start: Int, end: Int)

/** The match ranges of a hit, for the title, the heading, and the snippet. */
final case class HitRanges(title: List[TextRange], heading: List[TextRange], snippet: List[TextRange])

/** One ranked section of a search result. */
final case class SpecSectionHit(
    path: String,
    id: String,
    title: String,
    specType: String,
    heading: String,
    occurrence: Int,
    line: Int,
    endLine: Int,
    snippet: String,
    snippetLine: Int,
    ranges: HitRanges,
    score: Double,
    matched: Int,
    terms: Int
)

/** The result of a search: the best hits and how many sections matched in total. */
final case class SpecSearchResult(hits: List[SpecSectionHit], total: Int)

/** Term postings of one indexed field: the term ids and their counts, both sorted by id. */
final case class Postings(ids: Array[Int], counts: Array[Int])

/** A section with its indexed fields - internal to the search. */
final case class IndexedSection(
    headings: List[String],
    line: Int,
    endLine: Int,
    body: List[String],
    bodyLine: Int,
    headingTerms: Postings,
    bodyTerms: Postings,
    headingLength: Int,
    bodyLength: Int,
    flat: String
)

/** A spec file with its indexed fields - internal to the search. */
final case class IndexedFile(
    path: String,
    content: String,
    frontmatter: Frontmatter,
    id: String,
    title: String,
    specType: String,
    titleTerms: Postings,
    titleLength: Int,
    sections: List[IndexedSection]
)

/** The search index over the spec files - internal to the search; build it with `Search.indexSections`. */
final case class SectionIndex(
    vocabularyIds: Map[String, Int],
    vocabularyTerms: Vector[String],
    files: Map[String, IndexedFile],
    sectionCount: Int,
    df: Array[Int],
    sorted: Array[Int],
    averageTitle: Double,
    averageHeading: Double,
    averageBody: Double
)

/**
 * The ranked section search - a port of `tools/core/search.ts` of makingthematrix.github.io.
 *
 * Sections are indexed per field (title, heading, body) and ranked with BM25 (k1 1.2, b 0.75,
 * field weights 3/2/1), a phrase boost, and a coverage factor; unknown words expand to vocabulary
 * prefixes, and several query phrasings fuse into one ranking with reciprocal rank fusion (k 60).
 * Finished task-specs are skipped unless the filters ask for them.
 *
 * Unlike the original, the index is built in one pass: the CLI is one-shot, and the original's
 * incremental re-indexing parameter is never used by it.
 */
object Search {

  val DefaultSpecSearchLimit = 8

  private val K1 = 1.2
  private val B = 0.75
  private val TitleWeight = 3.0
  private val HeadingWeight = 2.0
  private val BodyWeight = 1.0
  private val PhraseBoost = 2.0
  private val RrfK = 60
  private val PrefixMinLength = 3
  private val PrefixExpansions = 32
  private val PrefixWeight = 0.7
  private val PartialSuffixTails = List(("i", "ng"), ("in", "g"))
  private val SnippetChars = 160
  private val SnippetLead = 48
  private val SnippetWordSlack = 16
  private val MaxCount = 0xffff

  private val FenceLine = new Regex("^ {0,3}(`{3,}|~{3,})")
  private val ListMarker = new Regex(s"^${Tokenize.JsSpaceClass}*(?:[-+*]|\\d+[.)])${Tokenize.JsSpaceClass}+")
  private val QuoteMarker = new Regex(s"^${Tokenize.JsSpaceClass}>${Tokenize.JsSpaceClass}?")

  /** The vocabulary being built while indexing - internal. */
  private final class Vocabulary {
    val ids = mutable.Map[String, Int]()
    val terms = mutable.ListBuffer[String]()
  }

  private final case class QueryOption(term: Int, idf: Double, weight: Double)
  private final case class QueryTerm(joined: Boolean, weight: Double, options: List[QueryOption])
  private final case class ParsedQuery(
      terms: List[QueryTerm],
      words: Int,
      weight: Double,
      phrase: Option[String],
      matchTerms: Set[String]
  )
  private final case class Scored(file: IndexedFile, section: IndexedSection, score: Double, matched: Int)
  private final class Fused(var scored: Scored, var query: ParsedQuery, var score: Double, var position: Int)
  private final case class SnippetLine(
      text: String,
      line: Int,
      ranges: List[TextRange],
      distinct: Int,
      phrase: Boolean
  )

  private def termIdOf(vocabulary: Vocabulary, term: String): Int = {
    vocabulary.ids.get(term) match {
      case Some(id) => id
      case None =>
        val id = vocabulary.terms.length
        vocabulary.terms += term
        vocabulary.ids(term) = id
        id
    }
  }

  private def postingsOf(counts: Map[Int, Int]): Postings = {
    val ids = counts.keys.toArray.sorted
    Postings(ids, ids.map(id => math.min(MaxCount, counts.getOrElse(id, 0))))
  }

  private def countOf(postings: Postings, id: Int): Int = {
    var low = 0
    var high = postings.ids.length - 1
    while (low <= high) {
      val mid = (low + high) >> 1
      val at = postings.ids(mid)
      if (at == id) return postings.counts(mid)
      if (at < id) low = mid + 1
      else high = mid - 1
    }
    0
  }

  private def indexFile(vocabulary: Vocabulary, entry: SpecContentEntry): IndexedFile = {
    val id = Parse.scalar(entry.frontmatter, Fields.Id).getOrElse("")
    val title = Parse.scalar(entry.frontmatter, Fields.Title).getOrElse(id)

    def field(text: String): (Postings, Int) = {
      val counts = mutable.Map[Int, Int]()
      val tokens = Tokenize.tokenize(text)
      for (token <- tokens) {
        val term = termIdOf(vocabulary, token.term)
        counts(term) = counts.getOrElse(term, 0) + 1
      }
      (postingsOf(counts.toMap), tokens.length)
    }

    val (titleTerms, titleLength) = field(s"$title $id")
    val sections = mutable.ListBuffer[IndexedSection]()
    for (section <- Sections.splitSections(entry.content)) {
      val heading = section.headings.mkString(" ")
      val body = section.body.mkString("\n")
      val (headingTerms, headingLength) = field(heading)
      val (bodyTerms, bodyLength) = field(body)
      if (headingLength + bodyLength != 0) {
        sections += IndexedSection(
          section.headings,
          section.line,
          section.endLine,
          section.body,
          section.bodyLine,
          headingTerms,
          bodyTerms,
          headingLength,
          bodyLength,
          s" ${Tokenize.flatten(s"$heading $body")}"
        )
      }
    }
    IndexedFile(
      entry.path,
      entry.content,
      entry.frontmatter,
      id,
      title,
      Parse.scalar(entry.frontmatter, Fields.Type).getOrElse(""),
      titleTerms,
      titleLength,
      sections.toList
    )
  }

  private def compareText(a: String, b: String): Int = a.compareTo(b)

  private def corpusOf(vocabulary: Vocabulary, files: Map[String, IndexedFile]): SectionIndex = {
    val df = Array.fill(vocabulary.terms.length)(0)
    var sectionCount = 0
    var title = 0
    var heading = 0
    var body = 0
    for (file <- files.values; section <- file.sections) {
      sectionCount += 1
      title += file.titleLength
      heading += section.headingLength
      body += section.bodyLength
      for (term <- file.titleTerms.ids) df(term) += 1
      for (term <- section.headingTerms.ids) {
        if (countOf(file.titleTerms, term) == 0) df(term) += 1
      }
      for (term <- section.bodyTerms.ids) {
        if (countOf(file.titleTerms, term) == 0 && countOf(section.headingTerms, term) == 0) df(term) += 1
      }
    }
    val sorted = df.indices
      .filter(term => df(term) > 0)
      .sortWith((a, b) => compareText(vocabulary.terms(a), vocabulary.terms(b)) < 0)
      .toArray
    def mean(total: Int): Double =
      if (sectionCount > 0 && total > 0) total.toDouble / sectionCount else 1.0
    SectionIndex(
      vocabulary.ids.toMap,
      vocabulary.terms.toVector,
      files,
      sectionCount,
      df,
      sorted,
      mean(title),
      mean(heading),
      mean(body)
    )
  }

  /** Indexes the spec files for the search, in one pass. */
  def indexSections(entries: List[SpecContentEntry]): SectionIndex = {
    val vocabulary = new Vocabulary
    val files = mutable.Map[String, IndexedFile]()
    for (entry <- entries) files(entry.path) = indexFile(vocabulary, entry)
    corpusOf(vocabulary, files.toMap)
  }

  private def idfOf(index: SectionIndex, df: Int): Double =
    math.log(1 + (index.sectionCount - df + 0.5) / (df + 0.5))

  private def dfOf(index: SectionIndex, term: Int): Int =
    if (term >= 0 && term < index.df.length) index.df(term) else 0

  private def wordOf(index: SectionIndex, term: Int): String =
    index.vocabularyTerms.lift(term).getOrElse("")

  private def known(index: SectionIndex, term: String): Option[Int] = {
    index.vocabularyIds.get(term) match {
      case Some(id) if dfOf(index, id) > 0 => Some(id)
      case _                               => None
    }
  }

  /** The vocabulary terms a surface expands to: prefix matches and the partial-suffix tails. */
  private def expand(index: SectionIndex, surface: String): List[QueryOption] = {
    val sorted = index.sorted
    var low = 0
    var high = sorted.length
    while (low < high) {
      val mid = (low + high) >> 1
      if (wordOf(index, sorted(mid)) < surface) low = mid + 1
      else high = mid
    }
    val found = mutable.Set[Int]()
    var at = low
    var scanning = true
    while (scanning && at < sorted.length) {
      val term = sorted(at)
      if (!wordOf(index, term).startsWith(surface)) scanning = false
      else {
        found += term
        at += 1
      }
    }
    for ((typed, rest) <- PartialSuffixTails if surface.endsWith(typed)) {
      known(index, Tokenize.stem(surface + rest)).foreach(found += _)
    }
    found.toList
      .sortWith { (a, b) =>
        val wordA = wordOf(index, a)
        val wordB = wordOf(index, b)
        if (wordA.length != wordB.length) wordA.length < wordB.length
        else if (dfOf(index, a) != dfOf(index, b)) dfOf(index, a) > dfOf(index, b)
        else compareText(wordA, wordB) < 0
      }
      .take(PrefixExpansions)
      .map(term => QueryOption(term, idfOf(index, dfOf(index, term)), PrefixWeight))
  }

  private def parseQuery(index: SectionIndex, text: String): ParsedQuery = {
    val terms = mutable.ListBuffer[QueryTerm]()
    val seen = mutable.Set[String]()
    for (token <- Tokenize.tokenize(text) if !seen.contains(token.term)) {
      seen += token.term
      val options = known(index, token.term) match {
        case Some(id) => List(QueryOption(id, idfOf(index, dfOf(index, id)), 1.0))
        case None =>
          if (token.surface.length >= PrefixMinLength) expand(index, token.surface) else Nil
      }
      val weight = options.foldLeft(0.0)((best, option) => math.max(best, option.idf))
      terms += QueryTerm(token.joined, if (weight != 0.0) weight else idfOf(index, 0), options)
    }
    val words = terms.filterNot(_.joined)
    val phrase = Tokenize.flatten(text)
    ParsedQuery(
      terms.toList,
      words.length,
      words.map(_.weight).sum,
      if (phrase.length >= PrefixMinLength) Some(s" $phrase") else None,
      terms.iterator.flatMap(_.options.iterator.map(option => wordOf(index, option.term))).toSet
    )
  }

  private def lengthNorm(length: Int, average: Double): Double = 1 - B + B * length / average

  private def compareScored(a: Scored, b: Scored): Int = {
    if (a.score != b.score) java.lang.Double.compare(b.score, a.score)
    else {
      val taskA = if (a.file.specType == Query.TaskSpecType) 1 else 0
      val taskB = if (b.file.specType == Query.TaskSpecType) 1 else 0
      if (taskA != taskB) taskA - taskB
      else {
        val byPath = compareText(a.file.path, b.file.path)
        if (byPath != 0) byPath
        else a.section.line - b.section.line
      }
    }
  }

  /** Ranks the sections of the files that pass the filters against one parsed query. */
  private def rank(index: SectionIndex, query: ParsedQuery, filters: Query.SpecFilters): List[Scored] = {
    if (query.terms.forall(_.options.isEmpty)) Nil
    else {
      val scored = mutable.ListBuffer[Scored]()
      for (file <- index.files.values if Query.matchesFilters(file.frontmatter, filters)) {
        val titleNorm = lengthNorm(file.titleLength, index.averageTitle)
        for (section <- file.sections) {
          val headingNorm = lengthNorm(section.headingLength, index.averageHeading)
          val bodyNorm = lengthNorm(section.bodyLength, index.averageBody)
          var score = 0.0
          var covered = 0.0
          var matched = 0
          for (term <- query.terms) {
            var best = 0.0
            for (option <- term.options) {
              val tf =
                TitleWeight * countOf(file.titleTerms, option.term) / titleNorm +
                  HeadingWeight * countOf(section.headingTerms, option.term) / headingNorm +
                  BodyWeight * countOf(section.bodyTerms, option.term) / bodyNorm
              if (tf > 0) best = math.max(best, option.weight * option.idf * tf / (K1 + tf))
            }
            if (best != 0.0) {
              score += best
              if (!term.joined) {
                matched += 1
                covered += term.weight
              }
            }
          }
          if (score != 0.0) {
            val coverage = if (query.weight > 0) covered / query.weight else 1.0
            val phrase = query.phrase.exists(section.flat.contains)
            scored += Scored(
              file,
              section,
              score * coverage * coverage * (if (phrase) PhraseBoost else 1.0),
              matched
            )
          }
        }
      }
      scored.toList.sortWith((a, b) => compareScored(a, b) < 0)
    }
  }

  private def rangesIn(text: String, terms: Set[String]): List[TextRange] = {
    val ranges = Tokenize.tokenize(text)
      .filter(token => terms.contains(token.term))
      .map(token => TextRange(token.start, token.end))
      .sortWith((a, b) => if (a.start != b.start) a.start < b.start else a.end > b.end)
    val merged = mutable.ListBuffer[TextRange]()
    for (range <- ranges) {
      merged.lastOption match {
        case Some(last) if range.start <= last.end =>
          merged(merged.length - 1) = last.copy(end = math.max(last.end, range.end))
        case _ => merged += range
      }
    }
    merged.toList
  }

  private def displayLine(line: String): String = {
    val withoutQuote = QuoteMarker.replaceFirstIn(line, "")
    val withoutList = ListMarker.replaceFirstIn(withoutQuote, "")
    Sections.cleanInline(withoutList)
  }

  /** Cuts a snippet line to the snippet window around its first match, shifting the ranges. */
  private def cut(text: String, ranges: List[TextRange]): (String, List[TextRange]) = {
    if (text.length <= SnippetChars) (text, ranges)
    else {
      val first = ranges.headOption.map(_.start).getOrElse(0)
      var start = math.max(0, math.min(first - SnippetLead, text.length - SnippetChars))
      if (start > 0) {
        val space = text.lastIndexOf(" ", start)
        if (space != -1 && start - space <= SnippetWordSlack) start = space + 1
      }
      var end = math.min(text.length, start + SnippetChars)
      if (end < text.length) {
        val space = text.lastIndexOf(" ", end)
        if (space > first && end - space <= SnippetWordSlack) end = space
      }
      val prefix = if (start > 0) "…" else ""
      val body = Tokenize.jsTrimEnd(text.substring(start, end))
      val shifted = ranges
        .filter(range => range.end > start && range.start < start + body.length)
        .map { range =>
          TextRange(
            math.max(range.start, start) - start + prefix.length,
            math.min(range.end, start + body.length) - start + prefix.length
          )
        }
      (s"$prefix$body${if (end < text.length) "…" else ""}", shifted)
    }
  }

  private def better(candidate: SnippetLine, best: Option[SnippetLine]): Boolean = {
    best match {
      case None => true
      case Some(current) =>
        if (candidate.distinct != current.distinct) candidate.distinct > current.distinct
        else if (candidate.phrase != current.phrase) candidate.phrase
        else candidate.ranges.length > current.ranges.length
    }
  }

  /** The best snippet line of a section for the query, cut to the window. */
  private def snippetOf(section: IndexedSection, query: ParsedQuery): (String, Int, List[TextRange]) = {
    var best: Option[SnippetLine] = None
    var fallback: Option[(String, Int)] = None
    for ((raw, offset) <- section.body.zipWithIndex if FenceLine.findFirstIn(raw).isEmpty) {
      val text = displayLine(raw)
      if (text.nonEmpty) {
        val line = section.bodyLine + offset
        if (fallback.isEmpty) fallback = Some((text, line))
        val matches = Tokenize.tokenize(text).filter(token => query.matchTerms.contains(token.term))
        if (matches.nonEmpty) {
          val candidate = SnippetLine(
            text,
            line,
            rangesIn(text, query.matchTerms),
            matches.iterator.map(_.term).toSet.size,
            query.phrase.exists(phrase => s" ${Tokenize.flatten(text)}".contains(phrase))
          )
          if (better(candidate, best)) best = Some(candidate)
        }
      }
    }
    best match {
      case Some(line) =>
        val (text, ranges) = cut(line.text, line.ranges)
        (text, line.line, ranges)
      case None =>
        fallback match {
          case Some((text, line)) => (cut(text, Nil)._1, line, Nil)
          case None               => ("", section.line, Nil)
        }
    }
  }

  private def occurrenceOf(file: IndexedFile, section: IndexedSection, heading: String): Int = {
    var occurrence = 0
    var i = 0
    while (i < file.sections.length) {
      val candidate = file.sections(i)
      if (candidate.headings.mkString(" › ") == heading) occurrence += 1
      if (candidate eq section) return occurrence
      i += 1
    }
    occurrence
  }

  private def hitOf(scored: Scored, query: ParsedQuery, score: Double): SpecSectionHit = {
    val file = scored.file
    val section = scored.section
    val heading = section.headings.mkString(" › ")
    val (snippet, snippetLine, snippetRanges) = snippetOf(section, query)
    SpecSectionHit(
      file.path,
      file.id,
      file.title,
      file.specType,
      heading,
      occurrenceOf(file, section, heading),
      section.line,
      section.endLine,
      snippet,
      snippetLine,
      HitRanges(
        rangesIn(file.title, query.matchTerms),
        rangesIn(heading, query.matchTerms),
        snippetRanges
      ),
      score,
      scored.matched,
      query.words
    )
  }

  /**
   * Searches the index with one or more query phrasings. A single phrasing ranks by score; several
   * fuse their rankings with reciprocal rank fusion. The limit falls back to the default when it
   * is not positive.
   */
  def searchSpecs(
      index: SectionIndex,
      queries: List[String],
      limit: Option[Int],
      filters: Query.SpecFilters
  ): SpecSearchResult = {
    val texts = queries.map(Tokenize.jsTrim).filter(_.nonEmpty).distinct
    val requested = limit.getOrElse(DefaultSpecSearchLimit)
    val effectiveLimit = if (requested > 0) requested else DefaultSpecSearchLimit
    val parsed = texts.map(text => parseQuery(index, text))
    val fused = mutable.Map[(String, Int), Fused]()
    for (query <- parsed) {
      for ((scored, position) <- rank(index, query, filters).zipWithIndex) {
        val share = if (parsed.length == 1) scored.score else 1.0 / (RrfK + position + 1)
        val key = (scored.file.path, scored.section.line)
        fused.get(key) match {
          case None => fused(key) = new Fused(scored, query, share, position)
          case Some(known) =>
            known.score += share
            if (position < known.position) {
              known.position = position
              known.scored = scored
              known.query = query
            }
        }
      }
    }
    val ordered = fused.values.toList.sortWith { (a, b) =>
      if (a.score != b.score) a.score > b.score
      else compareScored(a.scored, b.scored) < 0
    }
    SpecSearchResult(
      ordered.take(effectiveLimit).map(entry => hitOf(entry.scored, entry.query, entry.score)),
      ordered.length
    )
  }
}
