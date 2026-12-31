"""Measurement-driven tracking/leading presets for Chunks OpenType families.

Kerning lives in GPOS; tracking and line height remain application-level text styles.
No character-specific shaping feature is overwritten by a display typography preset.
"""
from __future__ import annotations
import math
from pathlib import Path

import numpy as np
from PIL import ImageFont
from fontTools.pens.boundsPen import BoundsPen

LABELS={
 'display':('Chunks','BIG FILES','BRIGHTER DAYS'),
 'heading':('Torrent Details','Cleanup Wizard','Downloads','Storage','Settings'),
 'body':('The.Wanderer.2024.mkv','Downloading 68%','Résumé télévision','1.8 TB free'),
 'small_labels':('Local','Remote','42 peers','Files (156)','Seeding'),
}

def glyph_ink_rows(pil, character):
    """Half-open ink bounds per nonempty row, relative to the glyph's baseline."""
    mask, (x, y) = pil.getmask2(character, mode='L', anchor='ls')
    width, height = mask.size
    if not width or not height:
        return {}
    ink = np.asarray(mask, dtype=np.uint8).reshape(height, width) >= 115
    rows = np.flatnonzero(ink.any(axis=1))
    left = ink.argmax(axis=1)
    right = width - ink[:, ::-1].argmax(axis=1)
    return {y + int(row): (x + int(left[row]), x + int(right[row])) for row in rows}


class GlyphSpacing:
    """Baseline ink and native shaping facts for the glyphs of one font at one size."""

    def __init__(self, fontpath, characters, px=126):
        self.font = ImageFont.truetype(str(fontpath), px, layout_engine=ImageFont.Layout.RAQM)
        self.ink = {char: glyph_ink_rows(self.font, char) for char in dict.fromkeys(characters)}
        self.unkerned = {char: self.font.getlength(char, features=['-kern']) for char in self.ink}
        self.shaped = {char: self.font.getlength(char) for char in self.ink}

    def gap(self, first, second, *, minimum_rows, vertical=None):
        left = self.ink[first]
        right = self.ink[second]
        common = left.keys() & right.keys()
        if vertical is not None:
            low, high = vertical
            common = [row for row in common if low <= row <= high]
        if len(common) < minimum_rows:
            return None
        advance = self.unkerned[first]
        distances = [advance + right[row][0] - left[row][1] for row in common]
        shaping = self.font.getlength(first + second) - self.shaped[first] - self.shaped[second]
        return float(np.percentile(distances, 18)) + shaping

    def sample(self, strings):
        for text in strings:
            for first, second in zip(text, text[1:]):
                if first.isspace() or second.isspace():
                    continue
                gap = self.gap(first, second, minimum_rows=6)
                if gap is not None:
                    yield gap


def ink_gaps_at_size(fontpath: Path, samples, px=126):
    """Measure shaped clearance between adjacent glyphs with overlapping ink."""
    strings = tuple(samples)
    characters = (char for text in strings for char in text if not char.isspace())
    return list(GlyphSpacing(fontpath, characters, px).sample(strings))


def safe_line_height(font):
    """Return minimum safe multiline height for the actual ALL-script glyph extents.

    This checks all glyphs, including complex-script marks. An explicitly
    Latin-only text style may use a smaller preferred line-height.
    """
    glyphset=font.getGlyphSet()
    low=math.inf;high=-math.inf
    for name in font.getGlyphOrder():
        p=BoundsPen(glyphset);glyphset[name].draw(p)
        if p.bounds:
            low=min(low,p.bounds[1]);high=max(high,p.bounds[3])
    em=font['head'].unitsPerEm
    return dict(low=round(low,2),high=round(high,2),
                minimum_multiscript_line_height_em=round(math.ceil(((high-low)/em+.06)*100)/100,2))


def measured_presets(fontpath, font, weight):
    """Conservative bounded tracking correction from visible UI string samples.

    The 20th-percentile space is an optical lower-tail measure. Native kerning
    already runs first. Presets are validated at multiple sizes by the audit.
    """
    goals={'display':.078, 'heading':.100, 'body':.122, 'small_labels':.138}
    limits={'display':(-.022,.010),'heading':(-.015,.014),
            'body':(-.004,.018),'small_labels':(0,.024)}
    track={}; details={}
    chars = (ch for strings in LABELS.values() for text in strings for ch in text if not ch.isspace())
    measurement = GlyphSpacing(fontpath, chars)
    for role, strings in LABELS.items():
        gaps = list(measurement.sample(strings))
        q20=float(np.percentile(gaps,20)) / 126 if gaps else goals[role]
        lo,hi=limits[role]
        delta=max(lo,min(hi,goals[role]-q20))
        track[role]=round(delta,4)
        details[role]={'observed_20pct_ink_gap_em':round(q20,4),
                       'target_ink_gap_em':goals[role],
                       'sampled_pairs':len(gaps),'lower_limit_em':lo,'upper_limit_em':hi}
    allscripts=safe_line_height(font)
    # Density thresholds for Latin-first UI; labels involving complex scripts use
    # the measured multi-script lower bound, not these tighter Latin presets.
    lines={'display_latin':1.14,'heading_latin':1.22,'body_latin':1.36,
           'small_labels_latin':1.42,
           'body_multiscript':max(1.60,allscripts['minimum_multiscript_line_height_em']),
           'small_labels_multiscript':max(1.65,allscripts['minimum_multiscript_line_height_em'])}
    return track,lines,{'ink_gap_measurements':details,'all_glyph_vertical_extents':allscripts}
