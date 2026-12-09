#!/usr/bin/env python3
"""Handwriting glyph template: a PDF you open as a book in Science Notes and write each character on,
plus the layout needed to cut your strokes back into per-character glyphs.

  python tools/glyph_template.py     -> training-data/glyphs/template.pdf, template-layout.json

Each row holds two characters; each character has a printed sample and 3 boxes with a baseline
(solid) and x-height line (dashed). Write one copy per box, sitting on the baseline.
Layout coordinates are fractions of the page width/height, so they map onto Science Notes book pages
(width 1000 units, height = 1000 * page aspect) or any other app that scales the page to width.
"""
import json, os
import matplotlib
matplotlib.use('pdf')
import matplotlib.pyplot as plt
from matplotlib.backends.backend_pdf import PdfPages
from matplotlib import font_manager as fm

OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'training-data', 'glyphs')
FONT = fm.FontProperties(fname='/System/Library/Fonts/Supplemental/STIXGeneral.otf')

# (shown, LaTeX token it renders) — letters/digits are their own token.
# Only letters and digits are re-drawn from your glyphs; Greek, symbols and maths stay as your
# original ink when a line is tidied (they read better that way).
CHARS = ([(c, c) for c in 'abcdefghijklmnopqrstuvwxyz'] + [(c, c) for c in 'ABCDEFGHIJKLMNOPQRSTUVWXYZ'] +
         [(c, c) for c in '0123456789'])

W, H = 8.27, 11.69                       # A4 inches
MX, TOP, BOT = 0.45, 0.85, 0.35          # margins (in)
ROW = 0.78                               # row height (in)
LABEL, BOX, GAP = 0.42, 0.98, 0.05       # label width, box width, gap (in)
COLW = LABEL + 3 * (BOX + GAP)
SAMPLES = 3


def main():
    os.makedirs(OUT, exist_ok=True)
    rows_per_page = int((H - TOP - BOT) // ROW)
    per_page = rows_per_page * 2
    pages = [CHARS[i:i + per_page] for i in range(0, len(CHARS), per_page)]
    layout = {'page_w_in': W, 'page_h_in': H, 'samples': SAMPLES, 'baseline_frac': 0.66, 'xline_frac': 0.40, 'pages': []}
    with PdfPages(os.path.join(OUT, 'template.pdf')) as pdf:
        for pi, chars in enumerate(pages):
            fig = plt.figure(figsize=(W, H)); ax = fig.add_axes([0, 0, 1, 1]); ax.set_xlim(0, W); ax.set_ylim(H, 0); ax.axis('off')
            ax.text(MX, 0.45, f'Glyph template — page {pi + 1}/{len(pages)}', fontsize=11, fontproperties=FONT, va='bottom')
            ax.text(MX, 0.66, 'Write one copy in each box, sitting on the solid baseline; the dashed line is your x-height. '
                    'Keep it inside the box.', fontsize=7.5, color='0.35', va='bottom')
            cells = []
            for i, (shown, tok) in enumerate(chars):
                r, c = i // 2, i % 2
                y0 = TOP + r * ROW; x0 = MX + c * (COLW + 0.25)
                ax.text(x0 + LABEL / 2, y0 + ROW * 0.66, shown, fontproperties=FONT, fontsize=17, ha='center', va='baseline', color='0.25')
                for s in range(SAMPLES):
                    bx = x0 + LABEL + s * (BOX + GAP); by = y0 + 0.04; bh = ROW - 0.08
                    ax.add_patch(plt.Rectangle((bx, by), BOX, bh, fill=False, lw=0.5, ec='0.6'))
                    base = by + bh * 0.66; xl = by + bh * 0.40
                    ax.plot([bx, bx + BOX], [base, base], lw=0.6, color='0.55')
                    ax.plot([bx, bx + BOX], [xl, xl], lw=0.4, color='0.7', ls=(0, (3, 3)))
                    cells.append({'token': tok, 'shown': shown, 'sample': s,
                                  'box': [bx / W, by / H, (bx + BOX) / W, (by + bh) / H],
                                  'baseline': base / H, 'xline': xl / H})
            layout['pages'].append({'page': pi, 'cells': cells})
            pdf.savefig(fig); plt.close(fig)
    json.dump(layout, open(os.path.join(OUT, 'template-layout.json'), 'w'), ensure_ascii=False, indent=1)
    print(len(CHARS), 'characters,', len(pages), 'pages ->', os.path.join(OUT, 'template.pdf'))


if __name__ == '__main__':
    main()
