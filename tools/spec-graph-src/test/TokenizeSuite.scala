package tools.core

/**
 * The tests of the tokenizer. The end-to-end suite covers the CLI; these pin the surfaces,
 * terms, and offsets the ranking depends on: camel-case and separator splitting, the joined
 * token, stopwords, the stemmer, and the fold.
 */
class TokenizeSuite extends munit.FunSuite {

  test("camel-case chunks yield the joined token first, then the pieces") {
    val tokens = Tokenize.tokenize("renameSession")
    assertEquals(tokens.map(_.surface), List("renamesession", "rename", "session"))
    assertEquals(tokens.map(_.joined), List(true, false, false))
    assertEquals(tokens.map(_.start), List(0, 0, 6))
    assertEquals(tokens.map(_.end), List(13, 6, 13))
  }

  test("separator chunks split, and stopword pieces are dropped but still join") {
    val tokens = Tokenize.tokenize("depends-on")
    assertEquals(tokens.map(_.surface), List("dependson", "depends"))
    assertEquals(tokens.map(_.term), List("dependson", "depend"))
    assertEquals(tokens.map(_.joined), List(true, false))
  }

  test("stopwords and one-letter surfaces are dropped") {
    assertEquals(Tokenize.tokenize("a an the"), Nil)
  }

  test("the stemmer follows the original's simplified Porter rules") {
    assertEquals(Tokenize.stem("passwords"), "password")
    assertEquals(Tokenize.stem("checks"), "check")
    assertEquals(Tokenize.stem("classes"), "class")
    assertEquals(Tokenize.stem("carefully"), "carefulli")
    assertEquals(Tokenize.stem("renaming"), "renam")
    // non-ASCII and short words are not stemmed
    assertEquals(Tokenize.stem("café"), "café")
    assertEquals(Tokenize.stem("is"), "is")
  }

  test("the fold lowercases, strips accents, and unifies the final sigma") {
    assertEquals(Tokenize.fold("ABC"), "abc")
    assertEquals(Tokenize.fold("Café"), "cafe")
    assertEquals(Tokenize.fold("ς"), "σ")
  }

  test("flatten reduces the text to folded words separated by single spaces") {
    assertEquals(Tokenize.flatten("Hello,   World!"), "hello world")
  }
}
