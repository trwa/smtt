"""Tests of scala_rules.py: each rule rejects its violation and accepts the compliant form.

Run as ``python3 -I -m unittest discover -s scripts/check -p 'test_*.py'`` from the repository root.
"""

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import scala_rules  # noqa: E402

MAIN = "src/main/scala/smtt/Example.scala"
TEST = "src/test/scala/smtt/ExampleTest.scala"


def documented_lines(count: int) -> str:
    """A documented object padded with comment lines to exactly ``count`` lines."""
    head = ["package smtt", "", "/** Doc. */", "object Example:"]
    return "\n".join(head + ["  // why"] * (count - len(head))) + "\n"


class FileLengthTest(unittest.TestCase):
    def test_a_main_file_of_401_lines_fails(self) -> None:
        findings = scala_rules.check_file(MAIN, documented_lines(401))
        self.assertEqual(len(findings), 1)
        self.assertIn("401 lines", findings[0])

    def test_a_main_file_of_400_lines_passes(self) -> None:
        self.assertEqual(scala_rules.check_file(MAIN, documented_lines(400)), [])

    def test_a_test_file_is_exempt(self) -> None:
        self.assertEqual(scala_rules.check_file(TEST, documented_lines(401)), [])

    def test_a_main_file_of_a_subproject_is_checked(self) -> None:
        bench = "bench/src/main/scala/smtt/bench/Example.scala"
        self.assertEqual(len(scala_rules.check_file(bench, documented_lines(401))), 1)
        self.assertEqual(len(scala_rules.check_file(bench, "object A\n")), 1)

    def test_a_test_file_of_a_subproject_is_exempt(self) -> None:
        bench = "bench/src/test/scala/smtt/bench/ExampleTest.scala"
        self.assertEqual(scala_rules.check_file(bench, documented_lines(401) + "object A\n"), [])

    def test_a_main_directory_deeper_in_a_test_path_is_not_main(self) -> None:
        odd = "src/test/scala/src/main/Example.scala"
        self.assertEqual(scala_rules.check_file(odd, documented_lines(401)), [])


class ScaladocTest(unittest.TestCase):
    def test_a_public_def_without_scaladoc_fails(self) -> None:
        text = "/** Doc. */\nobject A:\n  def f(x: Int): Int = x\n"
        findings = scala_rules.check_file(MAIN, text)
        self.assertEqual(len(findings), 1)
        self.assertIn(f"{MAIN}:3:", findings[0])
        self.assertIn("Scaladoc", findings[0])

    def test_a_public_def_with_scaladoc_passes(self) -> None:
        text = "/** Doc. */\nobject A:\n  /** Identity. */\n  def f(x: Int): Int = x\n"
        self.assertEqual(scala_rules.check_file(MAIN, text), [])

    def test_a_multiline_scaladoc_and_an_annotation_pass(self) -> None:
        text = "/** Doc\n  * more.\n  */\n@Compile\nobject A:\n  /** Doc. */\n  val x: Int = 1\n"
        self.assertEqual(scala_rules.check_file(MAIN, text), [])

    def test_a_private_def_passes(self) -> None:
        text = "/** Doc. */\nobject A:\n  private def f(x: Int): Int = x\n"
        self.assertEqual(scala_rules.check_file(MAIN, text), [])

    def test_members_of_a_private_scope_pass(self) -> None:
        text = "/** Doc. */\nobject A:\n  private object B:\n    def f(x: Int): Int = x\n"
        self.assertEqual(scala_rules.check_file(MAIN, text), [])

    def test_an_override_passes(self) -> None:
        text = "/** Doc. */\nclass A:\n  override def toString: String = \"a\"\n"
        self.assertEqual(scala_rules.check_file(MAIN, text), [])

    def test_a_local_val_in_a_def_body_passes(self) -> None:
        text = "/** Doc. */\nobject A:\n  /** Doc. */\n  def f(x: Int): Int =\n    val y = x\n    y\n"
        self.assertEqual(scala_rules.check_file(MAIN, text), [])

    def test_a_local_val_after_a_multiline_signature_passes(self) -> None:
        text = (
            "/** Doc. */\nobject A:\n  /** Doc. */\n  def f(\n      x: Int\n  ): Int =\n"
            "    val y = x\n    y\n"
        )
        self.assertEqual(scala_rules.check_file(MAIN, text), [])

    def test_a_member_after_a_multiline_signature_needs_scaladoc(self) -> None:
        text = (
            "/** Doc. */\nobject A:\n  /** Doc. */\n  def f(\n      x: Int\n  ): Int = x\n"
            "  def g: Int = 1\n"
        )
        self.assertEqual(len(scala_rules.check_file(MAIN, text)), 1)

    def test_a_plain_comment_is_not_scaladoc(self) -> None:
        text = "/* Doc. */\nobject A\n"
        self.assertEqual(len(scala_rules.check_file(MAIN, text)), 1)

    def test_a_blank_line_between_scaladoc_and_symbol_fails(self) -> None:
        text = "/** Doc. */\n\nobject A\n"
        self.assertEqual(len(scala_rules.check_file(MAIN, text)), 1)

    def test_each_kind_of_symbol_needs_scaladoc(self) -> None:
        for decl in ("object A", "class A", "trait A", "enum A", "type A = Int", "case class A(x: Int)"):
            with self.subTest(decl=decl):
                self.assertEqual(len(scala_rules.check_file(MAIN, decl + "\n")), 1)

    def test_an_annotation_on_the_line_of_the_definition_does_not_hide_it(self) -> None:
        for text in (
            "/** Doc. */\nobject A:\n  @tailrec def f = 1\n",
            '/** Doc. */\nobject A:\n  @nowarn("msg=x") def f = 1\n',
            "@Compile object X\n",
        ):
            with self.subTest(text=text):
                self.assertEqual(len(scala_rules.check_file(MAIN, text)), 1)

    def test_an_annotated_definition_is_not_skipped_as_an_annotation(self) -> None:
        text = "/** Doc. */\nobject A:\n  /** Doc. */\n  @tailrec def f = 1\n  @tailrec def g = 1\n"
        findings = scala_rules.check_file(MAIN, text)
        self.assertEqual(len(findings), 1)
        self.assertIn(f"{MAIN}:5:", findings[0])

    def test_a_triple_quote_in_a_line_comment_does_not_open_a_string(self) -> None:
        text = '/** Doc. */\nobject A:\n  // a triple quote """ here\n  def f = 1\n  def g = 2\n'
        self.assertEqual(len(scala_rules.check_file(MAIN, text)), 2)

    def test_a_triple_quote_in_a_trailing_comment_does_not_open_a_string(self) -> None:
        text = '/** Doc. */\nobject A:\n  /** Doc. */\n  val s = 1 // """\n  def g = 2\n'
        findings = scala_rules.check_file(MAIN, text)
        self.assertEqual(len(findings), 1)
        self.assertIn(f"{MAIN}:5:", findings[0])

    def test_a_triple_quoted_string_closed_on_its_line_keeps_the_rest_visible(self) -> None:
        text = '/** Doc. */\nobject A:\n  /** Doc. */\n  val s = """a // b"""\n  def g = 2\n'
        self.assertEqual(len(scala_rules.check_file(MAIN, text)), 1)

    def test_a_protected_def_needs_scaladoc(self) -> None:
        text = "/** Doc. */\nclass A:\n  protected def f(x: Int): Int = x\n"
        self.assertEqual(len(scala_rules.check_file(MAIN, text)), 1)

    def test_tests_are_exempt(self) -> None:
        self.assertEqual(scala_rules.check_file(TEST, "class ATest:\n  def f = 1\n"), [])

    def test_a_definition_inside_a_string_or_comment_is_ignored(self) -> None:
        text = '/** Doc. */\nobject A:\n  /* def f = 1\n  */\n  /** Doc. */\n  val s = """\n  def g = 1\n  """\n'
        self.assertEqual(scala_rules.check_file(MAIN, text), [])


class MarkerTest(unittest.TestCase):
    def test_a_todo_without_issue_fails(self) -> None:
        findings = scala_rules.check_file(TEST, "// TODO fix\n")
        self.assertEqual(len(findings), 1)
        self.assertIn("TODO(#<issue>)", findings[0])

    def test_a_fixme_without_issue_fails(self) -> None:
        self.assertEqual(len(scala_rules.check_file(TEST, "// FIXME later\n")), 1)

    def test_a_todo_with_issue_passes(self) -> None:
        self.assertEqual(scala_rules.check_file(TEST, "// TODO(#3): fix\n"), [])


class BannerTest(unittest.TestCase):
    def test_a_dash_banner_fails(self) -> None:
        findings = scala_rules.check_file(TEST, "// --------\n")
        self.assertEqual(len(findings), 1)
        self.assertIn("banner", findings[0])

    def test_other_banners_fail(self) -> None:
        for line in ("//////////", "/* ======== */", "// ***", "  // ~~~~~~"):
            with self.subTest(line=line):
                self.assertEqual(len(scala_rules.check_file(TEST, line + "\n")), 1)

    def test_a_banner_inside_a_block_comment_fails(self) -> None:
        self.assertEqual(len(scala_rules.check_file(TEST, "/*\n * ------\n */\n")), 1)

    def test_scaladoc_code_fences_and_prose_pass(self) -> None:
        text = "/** Example:\n  * {{{\n  * f(1)\n  * }}}\n  */\n// why: 2^248 - 1\n"
        self.assertEqual(scala_rules.check_file(TEST, text), [])


class CommentWidthTest(unittest.TestCase):
    def test_a_comment_line_over_100_columns_fails(self) -> None:
        for text in (
            "// " + "w" * 98 + "\n",
            "/** " + "w" * 94 + " */\n",
            "/** Doc\n  * " + "w" * 97 + "\n  */\n",
        ):
            with self.subTest(text=text):
                findings = scala_rules.check_file(TEST, text)
                self.assertEqual(len(findings), 1)
                self.assertIn("101 columns", findings[0])

    def test_a_comment_line_of_100_columns_passes(self) -> None:
        text = "// " + "w" * 97 + "\n/** Doc\n  * " + "w" * 96 + "\n  */\n"
        self.assertEqual(scala_rules.check_file(TEST, text), [])

    def test_long_code_and_strings_are_left_to_scalafmt(self) -> None:
        text = 'val s = "' + "w" * 100 + '" // why\nval t = """\n' + "w" * 120 + '\n"""\n'
        self.assertEqual(scala_rules.check_file(TEST, text), [])


class SuppressionTest(unittest.TestCase):
    def test_a_bare_nowarn_fails(self) -> None:
        for line in ("@nowarn", "@nowarn()", "@nowarn def f = 1", "@annotation.nowarn"):
            with self.subTest(line=line):
                findings = scala_rules.check_file(TEST, line + "\n")
                self.assertEqual(len(findings), 1)
                self.assertIn("nowarn", findings[0])

    def test_a_filtered_nowarn_passes(self) -> None:
        for line in ('@nowarn("msg=unused")', '@nowarn("cat=deprecation")'):
            with self.subTest(line=line):
                self.assertEqual(scala_rules.check_file(TEST, line + "\n"), [])

    def test_a_scalafix_suppression_without_rule_or_reason_fails(self) -> None:
        for line in (
            "// scalafix:ok",
            "// scalafix:off",
            "val x = y.asInstanceOf[Int] // scalafix:ok DisableSyntax.asInstanceOf",
            # scalafix reads the text after a colon as more rule names, so the suppression
            # stops working: the reason goes after a semicolon.
            "val x = y.asInstanceOf[Int] // scalafix:ok DisableSyntax.asInstanceOf: the cast",
        ):
            with self.subTest(line=line):
                findings = scala_rules.check_file(TEST, line + "\n")
                self.assertEqual(len(findings), 1)
                self.assertIn("scalafix", findings[0])

    def test_a_scalafix_suppression_with_rule_and_reason_passes(self) -> None:
        for line in (
            "val x = y.asInstanceOf[Int] // scalafix:ok DisableSyntax.asInstanceOf; the blueprint cast",
            "// scalafix:off DisableSyntax.var, DisableSyntax.while; a hot loop",
            "// scalafix:on",
        ):
            with self.subTest(line=line):
                self.assertEqual(scala_rules.check_file(TEST, line + "\n"), [])


class CoveragePragmaTest(unittest.TestCase):
    def test_a_coverage_off_pragma_fails(self) -> None:
        findings = scala_rules.check_file(MAIN, "// $COVERAGE-OFF$\n")
        self.assertEqual(len(findings), 1)
        self.assertIn("coverage", findings[0])


if __name__ == "__main__":
    unittest.main()
