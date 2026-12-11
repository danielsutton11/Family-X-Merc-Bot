"""Shared layout for the Merc Bot PDF guides (reportlab). Each guide script describes its
content as a list of blocks and calls build(). Output goes to src/main/resources/guides/.

Blocks: ("h1", text) · ("h2", text) · ("p", text) · ("ul", [items]) · ("ol", [items])
        · ("table", [headers], [rows], [column fractions]) · ("note", text)
Text may use <b>…</b> and <i>…</i>.

Run: python3 tools/guides/requesters.py  (needs reportlab and the DejaVu fonts)
"""
import os
from reportlab.lib.colors import Color
from reportlab.lib.pagesizes import A4
from reportlab.lib.styles import ParagraphStyle
from reportlab.lib.units import cm
from reportlab.pdfbase import pdfmetrics
from reportlab.pdfbase.ttfonts import TTFont
from reportlab.platypus import (BaseDocTemplate, Frame, KeepTogether, ListFlowable, ListItem, PageBreak,
                                PageTemplate, Paragraph, Spacer, Table, TableStyle)

FONT_DIR = "/usr/share/fonts/truetype/dejavu"
pdfmetrics.registerFont(TTFont("DejaVu", os.path.join(FONT_DIR, "DejaVuSans.ttf")))
pdfmetrics.registerFont(TTFont("DejaVu-Bold", os.path.join(FONT_DIR, "DejaVuSans-Bold.ttf")))
pdfmetrics.registerFont(TTFont("DejaVu-Oblique", os.path.join(FONT_DIR, "DejaVuSans-Oblique.ttf")))
pdfmetrics.registerFont(TTFont("DejaVu-BoldOblique", os.path.join(FONT_DIR, "DejaVuSans-BoldOblique.ttf")))
from reportlab.lib.fonts import addMapping
addMapping("DejaVu", 0, 0, "DejaVu")
addMapping("DejaVu", 1, 0, "DejaVu-Bold")
addMapping("DejaVu", 0, 1, "DejaVu-Oblique")
addMapping("DejaVu", 1, 1, "DejaVu-BoldOblique")

GOLD = Color(0.721569, 0.564706, 0.109804)
INK = Color(0.105882, 0.113725, 0.141176)
GREY = Color(0.423529, 0.431373, 0.447059)
BLUE = Color(0.301961, 0.356863, 0.839216)
ZEBRA = Color(0.945098, 0.94902, 0.972549)
GRID = Color(0.85098, 0.858824, 0.890196)
NOTE_BG = Color(1.0, 0.960784, 0.87451)
NOTE_LINE = Color(0.890196, 0.780392, 0.478431)
WHITE = Color(1, 1, 1)

MARGIN = 2 * cm
WIDTH = A4[0] - 2 * MARGIN

S = {
    "kicker": ParagraphStyle("kicker", fontName="DejaVu-Bold", fontSize=8.8, textColor=GOLD, leading=12),
    "title": ParagraphStyle("title", fontName="DejaVu-Bold", fontSize=26, textColor=INK, leading=32, spaceBefore=4),
    "sub": ParagraphStyle("sub", fontName="DejaVu", fontSize=11, textColor=GREY, leading=15, spaceAfter=10),
    "who": ParagraphStyle("who", fontName="DejaVu", fontSize=8.6, textColor=INK, leading=12),
    "toch": ParagraphStyle("toch", fontName="DejaVu-Bold", fontSize=10.8, textColor=BLUE, leading=14,
                           spaceBefore=12, spaceAfter=3),
    "toc": ParagraphStyle("toc", fontName="DejaVu", fontSize=9.4, textColor=INK, leading=12.5),
    "h1": ParagraphStyle("h1", fontName="DejaVu-Bold", fontSize=15.5, textColor=INK, leading=20, spaceBefore=14,
                         spaceAfter=6),
    "h2": ParagraphStyle("h2", fontName="DejaVu-Bold", fontSize=10.8, textColor=BLUE, leading=14, spaceBefore=8,
                         spaceAfter=2),
    "p": ParagraphStyle("p", fontName="DejaVu", fontSize=9.6, textColor=INK, leading=14.4, spaceAfter=6),
    "li": ParagraphStyle("li", fontName="DejaVu", fontSize=9.6, textColor=INK, leading=14.4),
    "th": ParagraphStyle("th", fontName="DejaVu-Bold", fontSize=8.4, textColor=WHITE, leading=11),
    "td": ParagraphStyle("td", fontName="DejaVu", fontSize=8.4, textColor=INK, leading=11.5),
    "note": ParagraphStyle("note", fontName="DejaVu", fontSize=8.6, textColor=INK, leading=13),
}


def _page(label):
    def draw(canvas, doc):
        canvas.saveState()
        canvas.setFillColor(GOLD)
        canvas.rect(0, A4[1] - 22.7, A4[0], 22.7, stroke=0, fill=1)
        canvas.setFont("DejaVu", 7.2)
        canvas.setFillColor(GREY)
        canvas.drawString(MARGIN, 32, "Family X Merc Bot · " + label)
        canvas.drawRightString(A4[0] - MARGIN, 32, "Page %d" % doc.page)
        canvas.restoreState()
    return draw


def _table(headers, rows, fractions):
    data = [[Paragraph(h, S["th"]) for h in headers]]
    data += [[Paragraph(c, S["td"]) for c in r] for r in rows]
    t = Table(data, colWidths=[f * (WIDTH - 12) for f in fractions], repeatRows=1)
    style = [
        ("BACKGROUND", (0, 0), (-1, 0), INK),
        ("GRID", (0, 0), (-1, -1), 0.6, GRID),
        ("VALIGN", (0, 0), (-1, -1), "TOP"),
        ("LEFTPADDING", (0, 0), (-1, -1), 5),
        ("RIGHTPADDING", (0, 0), (-1, -1), 5),
        ("TOPPADDING", (0, 0), (-1, -1), 4),
        ("BOTTOMPADDING", (0, 0), (-1, -1), 5),
    ]
    for i in range(1, len(data)):
        if i % 2 == 0:
            style.append(("BACKGROUND", (0, i), (-1, i), ZEBRA))
    t.setStyle(TableStyle(style))
    return t


def _box(text, style, bg, line):
    t = Table([[Paragraph(text, style)]], colWidths=[WIDTH - 12])
    t.setStyle(TableStyle([
        ("BACKGROUND", (0, 0), (-1, -1), bg),
        ("BOX", (0, 0), (-1, -1), 0.8, line),
        ("LEFTPADDING", (0, 0), (-1, -1), 8),
        ("RIGHTPADDING", (0, 0), (-1, -1), 8),
        ("TOPPADDING", (0, 0), (-1, -1), 6),
        ("BOTTOMPADDING", (0, 0), (-1, -1), 7),
    ]))
    return t


def _list(items, ordered):
    flow = [ListItem(Paragraph(i, S["li"]), leftIndent=14) for i in items]
    if ordered:
        return ListFlowable(flow, bulletType="1", bulletFormat="%s.", bulletFontName="DejaVu", bulletFontSize=9.6, leftIndent=14,
                            spaceAfter=6)
    return ListFlowable(flow, bulletType="bullet", start="•", bulletFontName="DejaVu", bulletFontSize=12,
                        leftIndent=14, spaceAfter=6)


def build(filename, label, title, subtitle, who, blocks):
    out = os.path.join(os.path.dirname(__file__), "..", "..", "src", "main", "resources", "guides", filename)
    doc = BaseDocTemplate(out, pagesize=A4, leftMargin=MARGIN, rightMargin=MARGIN, topMargin=MARGIN,
                          bottomMargin=MARGIN, title=filename[:-4], author="Family X Merc Bot")
    frame = Frame(MARGIN, MARGIN, WIDTH, A4[1] - 2 * MARGIN, id="body")
    doc.addPageTemplates([PageTemplate(id="page", frames=[frame], onPage=_page(label))])

    story = [Spacer(1, 3 * cm), Paragraph("Family X Merc Bot", S["kicker"]), Paragraph(title, S["title"]),
             Paragraph(subtitle, S["sub"]), _box("<b>Who this is for:</b> " + who, S["who"], NOTE_BG, NOTE_LINE),
             Paragraph("In this guide", S["toch"])]
    headings = [b[1] for b in blocks if b[0] == "h1"]
    story += [Paragraph(h, S["toc"]) for h in headings]
    story.append(PageBreak())

    pending_heading = []
    for b in blocks:
        kind = b[0]
        if kind == "h1":
            pending_heading = [Paragraph(b[1], S["h1"])]
            continue
        if kind == "h2":
            pending_heading.append(Paragraph(b[1], S["h2"]))
            continue
        if kind == "p":
            # A line introducing a list or table (ends with ":") stays on the same page as it.
            f = Paragraph(b[1], ParagraphStyle("pk", parent=S["p"], keepWithNext=b[1].rstrip().endswith(":")))
        elif kind in ("ul", "ol"):
            f = _list(b[1], kind == "ol")
        elif kind == "table":
            f = _table(b[1], b[2], b[3])
            if len(b[2]) <= 10:
                f = KeepTogether([f])  # short tables aren't split across pages
        elif kind == "note":
            f = _box(b[1], S["note"], NOTE_BG, NOTE_LINE)
        else:
            raise ValueError(kind)
        if pending_heading:
            # Keep a heading with what follows it (a long table still splits, after its heading).
            story.append(KeepTogether(pending_heading + [f]))
            pending_heading = []
        else:
            story.append(f)
        if kind in ("table", "note"):
            story.append(Spacer(1, 8))
    doc.build(story)
    return out
