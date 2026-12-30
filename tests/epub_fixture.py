"""生成跨章节定位、pre 锚点和无效文档测试样本。仅使用 Python 标准库。"""
from pathlib import Path
from zipfile import ZipFile

root = Path("build/fixtures")
root.mkdir(parents=True, exist_ok=True)
(root / "02-empty.epub").write_bytes(b"")
with ZipFile(root / "01-code.epub", "w") as z:
    z.writestr("mimetype", "application/epub+zip")
    z.writestr("META-INF/container.xml", """<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
      <rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""")
    z.writestr("book.opf", """<package xmlns="http://www.idpf.org/2007/opf" version="3.0">
      <manifest><item id="nav" properties="nav" href="nav.xhtml" media-type="application/xhtml+xml"/>
      <item id="a" href="a.xhtml" media-type="application/xhtml+xml"/>
      <item id="b" href="b.xhtml" media-type="application/xhtml+xml"/></manifest>
      <spine><itemref idref="a"/><itemref idref="b"/></spine></package>""")
    z.writestr("nav.xhtml", """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
      <body><nav epub:type="toc"><ol>
      <li><a href="a.xhtml">Introduction</a></li>
      <li><a href="a.xhtml#example">Code example</a></li>
      <li><a href="a.xhtml#end">Last example</a></li>
      <li><a href="b.xhtml">Second chapter</a></li>
      </ol></nav></body></html>""")
    lines = "".join(f"        line {i:03d}\n" for i in range(240))
    z.writestr("a.xhtml", '<html xmlns="http://www.w3.org/1999/xhtml"><body>' +
               "<p>Introduction to this chapter.</p>" * 100 +
               '<pre id="example">FIRST CODE TARGET\n' + lines +
               '</pre><h2 id="end">FINAL CODE TARGET</h2><p>End.</p></body></html>')
    z.writestr("b.xhtml", '<html xmlns="http://www.w3.org/1999/xhtml"><body><h1>Second chapter</h1>' +
               "<p>Text after the code.</p>" * 120 + "</body></html>")
