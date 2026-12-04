"""Unit tests for the static HTML artifact viewer (artifact-viewer/index.html)."""

from __future__ import annotations

import re
import unittest
from html.parser import HTMLParser
from pathlib import Path
from typing import Dict, List, Optional, Tuple

REPO_ROOT = Path(__file__).resolve().parents[2]
VIEWER_HTML = REPO_ROOT / "artifact-viewer" / "index.html"


class _ViewerHtmlParser(HTMLParser):
    def __init__(self) -> None:
        super().__init__()
        self.metas: List[Dict[str, Optional[str]]] = []
        self.iframes: List[Dict[str, Optional[str]]] = []
        self.external_scripts: List[str] = []
        self.external_links: List[str] = []
        self.scripts: List[str] = []
        self._in_script = False
        self._script_buf: List[str] = []

    def handle_starttag(self, tag: str, attrs: List[Tuple[str, Optional[str]]]) -> None:
        attr_map: Dict[str, Optional[str]] = {k.lower(): v for k, v in attrs}
        tag_lower = tag.lower()
        if tag_lower == "meta":
            self.metas.append(attr_map)
        elif tag_lower == "iframe":
            self.iframes.append(attr_map)
        elif tag_lower == "script":
            src = attr_map.get("src")
            if src:
                self.external_scripts.append(src)
            self._in_script = True
            self._script_buf = []
        elif tag_lower == "link":
            href = attr_map.get("href")
            if href:
                self.external_links.append(href)

    def handle_endtag(self, tag: str) -> None:
        if tag.lower() == "script" and self._in_script:
            self.scripts.append("".join(self._script_buf))
            self._in_script = False
            self._script_buf = []

    def handle_data(self, data: str) -> None:
        if self._in_script:
            self._script_buf.append(data)


def _parse_csp(policy: str) -> Dict[str, List[str]]:
    directives: Dict[str, List[str]] = {}
    for raw_part in policy.split(";"):
        part = raw_part.strip()
        if not part:
            continue
        tokens = part.split()
        directives[tokens[0].lower()] = tokens[1:]
    return directives


def _extract_js_regex(script: str, var_name: str) -> str:
    match = re.search(rf"var\s+{re.escape(var_name)}\s*=\s*/([^/]+)/;", script)
    if not match:
        raise AssertionError(f"Could not find JS regex literal for {var_name}")
    return match.group(1)


class ViewerStaticInvariantsTest(unittest.TestCase):
    html_text: str
    parser: _ViewerHtmlParser
    script: str

    @classmethod
    def setUpClass(cls) -> None:
        cls.html_text = VIEWER_HTML.read_text(encoding="utf-8")
        cls.parser = _ViewerHtmlParser()
        cls.parser.feed(cls.html_text)
        cls.script = "\n".join(cls.parser.scripts)

    def test_self_contained_zero_external_dependencies(self) -> None:
        self.assertEqual(self.parser.external_scripts, [], "Viewer must not load external scripts")
        self.assertEqual(
            self.parser.external_links,
            [],
            "Viewer must not load external stylesheets/links",
        )
        self.assertEqual(len(self.parser.scripts), 1, "Expected a single inline viewer script")

    def test_iframe_sandbox_isolation_invariants(self) -> None:
        self.assertEqual(len(self.parser.iframes), 1, "Expected exactly one artifact iframe")
        iframe = self.parser.iframes[0]
        self.assertEqual(iframe.get("id"), "artifact-frame")
        self.assertEqual(iframe.get("referrerpolicy"), "no-referrer")

        sandbox_tokens = set((iframe.get("sandbox") or "").split())
        self.assertEqual(
            sandbox_tokens,
            {"allow-scripts", "allow-forms", "allow-modals"},
            "Iframe sandbox must allow only scripts, forms, and modals",
        )
        for forbidden in (
            "allow-same-origin",
            "allow-top-navigation",
            "allow-top-navigation-by-user-activation",
            "allow-popups",
            "allow-downloads",
        ):
            self.assertNotIn(forbidden, sandbox_tokens)

    def test_strict_csp_and_referrer_meta(self) -> None:
        csp_metas = [m for m in self.parser.metas if (m.get("http-equiv") or "").lower() == "content-security-policy"]
        self.assertEqual(len(csp_metas), 1, "Expected exactly one CSP meta tag")
        csp_content = csp_metas[0].get("content") or ""
        directives = _parse_csp(csp_content)

        self.assertEqual(directives.get("default-src"), ["'none'"])
        self.assertEqual(directives.get("object-src"), ["'none'"])
        self.assertEqual(directives.get("base-uri"), ["'none'"])
        self.assertEqual(directives.get("frame-src"), ["'none'"])
        self.assertEqual(
            set(directives.get("connect-src", [])),
            {"https://api.github.com", "https://gist.githubusercontent.com"},
        )
        # Interactive srcdoc artifacts inherit the outer CSP and require inline/https/data/blob support.
        self.assertIn("'unsafe-inline'", directives.get("script-src", []))
        self.assertIn("https:", directives.get("script-src", []))
        self.assertNotIn("'unsafe-eval'", directives.get("script-src", []))
        self.assertIn("'unsafe-inline'", directives.get("style-src", []))
        self.assertIn("https:", directives.get("img-src", []))
        self.assertIn("data:", directives.get("img-src", []))
        self.assertIn("blob:", directives.get("img-src", []))

        referrer_metas = [m for m in self.parser.metas if (m.get("name") or "").lower() == "referrer"]
        self.assertEqual(len(referrer_metas), 1)
        self.assertEqual(referrer_metas[0].get("content"), "no-referrer")

    def test_no_dangerous_dom_sinks_in_viewer_script(self) -> None:
        forbidden_patterns = (
            r"\.innerHTML\b",
            r"\.outerHTML\b",
            r"\bdocument\.write\b",
            r"\binsertAdjacentHTML\b",
            r"\beval\s*\(",
            r"\bnew\s+Function\s*\(",
        )
        for pattern in forbidden_patterns:
            with self.subTest(pattern=pattern):
                self.assertIsNone(
                    re.search(pattern, self.script),
                    f"Viewer script must not use dangerous sink matching {pattern}",
                )

    def test_viewer_supports_gist_only_with_size_and_sandbox_guards(self) -> None:
        self.assertNotIn("#v1.", self.html_text)
        self.assertNotIn("DecompressionStream", self.script)
        self.assertIn("GIST_RAW_ORIGIN = 'https://gist.githubusercontent.com/'", self.script)
        self.assertIn("MAX_DECOMPRESSED_BYTES", self.script)
        self.assertIn("enforceIframeSandbox", self.script)
        self.assertIn("hashchange", self.script)
        self.assertIn("AbortController", self.script)

    def test_gist_id_regex_validation(self) -> None:
        pattern = _extract_js_regex(self.script, "GIST_ID_RE")
        self.assertEqual(pattern, "^[a-fA-F0-9]{10,64}$")
        regex = re.compile(pattern)

        valid_ids = [
            "0123456789",
            "abcdef0123456789abcd",
            "ABCDEF0123456789abcdef0123456789",
            "a" * 64,
        ]
        for gist_id in valid_ids:
            with self.subTest(valid=gist_id):
                self.assertIsNotNone(regex.match(gist_id))

        invalid_ids = [
            "",
            "123456789",
            "a" * 65,
            "012345678g",
            "../../etc/passwd",
            "0123456789abcdef?foo=1",
            "0123456789abcdef/raw",
            "0123456789abcdef#frag",
            " 0123456789abcdef",
        ]
        for gist_id in invalid_ids:
            with self.subTest(invalid=gist_id):
                self.assertIsNone(regex.match(gist_id))


if __name__ == "__main__":
    unittest.main()
