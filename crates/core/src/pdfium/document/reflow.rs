//! Modo lectura: lee con PDFium las letras, los dibujos y los enlaces de
//! una página, y los pasa a `crate::reflow`, que los convierte en bloques.

use super::super::sys;
use super::{Document, FormKind, Link};
use crate::reflow::{self, Block, BodyStyle, Graphic, PageInput, PageParts, Rect, Word};
use std::collections::HashMap;
use std::ffi::{c_int, c_ulong, c_void};
use std::rc::Rc;

/// Páginas que se miran para saber si el documento es de leer.
const SAMPLE_PAGES: usize = 6;
/// Letras de texto corrido por página (de media) para ofrecer el modo.
const MIN_PROSE: usize = 350;
/// Campos de formulario por página (de media) a partir de los que es un
/// formulario para rellenar: recolocado no serviría.
const MAX_FIELDS: usize = 6;
/// Páginas que se guardan a cada lado de la última pedida.
const KEEP: usize = 4;

#[derive(Default)]
pub(super) struct ReflowCache {
    parts: HashMap<usize, Rc<PageParts>>,
    blocks: HashMap<usize, Rc<Vec<Block>>>,
    body: Option<BodyStyle>,
    suitable: Option<bool>,
}

/// De coordenadas de página a puntos desde la esquina de arriba a la
/// izquierda, con la página como se ve (girada y recortada).
#[derive(Clone, Copy)]
struct ToView {
    a: f64,
    b: f64,
    c: f64,
    d: f64,
    e: f64,
    f: f64,
}

impl ToView {
    fn point(&self, x: f64, y: f64) -> (f32, f32) {
        ((self.a * x + self.c * y + self.e) as f32, (self.b * x + self.d * y + self.f) as f32)
    }
    fn vector(&self, x: f64, y: f64) -> (f32, f32) {
        ((self.a * x + self.c * y) as f32, (self.b * x + self.d * y) as f32)
    }
    fn rect(&self, l: f64, t: f64, r: f64, b: f64) -> Rect {
        let (x0, y0) = self.point(l, t);
        let (x1, y1) = self.point(r, b);
        Rect::new(x0.min(x1), y0.min(y1), x0.max(x1), y0.max(y1))
    }
}

/// La fuente de un trozo de texto.
#[derive(Clone, Copy, Default, PartialEq)]
struct FontStyle {
    bold: bool,
    italic: bool,
    mono: bool,
    math: bool,
}

unsafe fn font_style(tp: sys::FPDF_TEXTPAGE, i: c_int) -> FontStyle {
    unsafe {
        let mut flags: c_int = 0;
        let mut buf = [0u8; 160];
        let n = sys::FPDFText_GetFontInfo(tp, i, buf.as_mut_ptr() as *mut c_void, buf.len() as c_ulong, &mut flags) as usize;
        let name = if n > 0 && n <= buf.len() { String::from_utf8_lossy(&buf[..n - 1]).to_string() } else { String::new() };
        // Sin el prefijo de los subconjuntos («ABCDEF+»).
        let name = name.split_once('+').map_or(name.as_str(), |(_, n)| n).to_lowercase();
        let has = |l: &[&str]| l.iter().any(|p| name.contains(p));
        let starts = |l: &[&str]| l.iter().any(|p| name.starts_with(p));
        FontStyle {
            bold: has(&["bold", "black", "heavy", "semibold", "demi"]) || starts(&["cmbx", "sfbx", "cmssbx"]) || name.ends_with("-bd") || sys::FPDFText_GetFontWeight(tp, i) >= 650 || flags & 0x40000 != 0,
            italic: has(&["italic", "oblique"]) || starts(&["cmti", "sfti", "cmsl"]) || name.ends_with("-it") || flags & 0x40 != 0,
            mono: has(&["courier", "mono", "consol", "menlo", "typewriter"]) || starts(&["cmtt", "sftt"]) || flags & 1 != 0,
            math: starts(&["cmmi", "cmsy", "cmex", "msam", "msbm", "eufm", "rsfs", "euler"]) || has(&["math"]),
        }
    }
}

impl Document {
    /// El documento se puede leer recolocado: tiene bastante texto seguido y
    /// no es un formulario dinámico.
    pub fn reading_mode_available(&self) -> bool {
        if let Some(v) = self.reflow.borrow().suitable {
            return v;
        }
        let v = self.kind != FormKind::XfaFull && !self.is_dynamic_xfa() && self.has_prose();
        self.reflow.borrow_mut().suitable = Some(v);
        v
    }

    fn has_prose(&self) -> bool {
        let sample = self.sample_pages();
        if sample.is_empty() || sample.iter().map(|&p| self.field_count(p)).sum::<usize>() > MAX_FIELDS * sample.len() {
            return false;
        }
        // Con poco texto (un plano, un escaneo sin OCR) no hace falta más.
        if sample.iter().map(|&p| self.text_char_count(p) as usize).sum::<usize>() < MIN_PROSE * (sample.len() - 1).max(1) {
            return false;
        }
        if sample.iter().any(|&p| reflow::right_to_left(&self.page_blocks(p))) {
            return false;
        }
        let mut prose: Vec<usize> = sample.iter().map(|&p| reflow::prose_chars(&self.page_blocks(p))).collect();
        // Sin la peor de las páginas (una portada, un índice, en blanco).
        prose.sort_unstable();
        if prose.len() > 2 {
            prose.remove(0);
        }
        prose.iter().sum::<usize>() >= MIN_PROSE * prose.len()
    }

    /// Campos de formulario de una página.
    fn field_count(&self, idx: usize) -> usize {
        let page = self.page(idx);
        if self.kind == FormKind::None || page.is_null() {
            return 0;
        }
        unsafe {
            (0..sys::FPDFPage_GetAnnotCount(page))
                .filter(|&i| {
                    let a = sys::FPDFPage_GetAnnot(page, i);
                    if a.is_null() {
                        return false;
                    }
                    let widget = sys::FPDFAnnot_GetSubtype(a) as u32 == sys::FPDF_ANNOT_WIDGET;
                    sys::FPDFPage_CloseAnnot(a);
                    widget
                })
                .count()
        }
    }

    /// Unas cuantas páginas repartidas por el documento.
    fn sample_pages(&self) -> Vec<usize> {
        let n = self.page_count();
        let k = n.min(SAMPLE_PAGES);
        (0..k).map(|i| if k < 2 { 0 } else { i * (n - 1) / (k - 1) }).collect()
    }

    /// Las páginas cambiaron: lo guardado ya no vale.
    pub fn reflow_changed(&self) {
        *self.reflow.borrow_mut() = ReflowCache::default();
    }

    /// Los bloques de una página para el modo lectura. Un párrafo partido
    /// entre dos páginas sale entero en la primera.
    pub fn reflow_page(&self, idx: usize) -> Vec<Block> {
        if idx >= self.page_count() {
            return Vec::new();
        }
        let style = self.body_style();
        let mut blocks = (*self.page_blocks(idx)).clone();
        // Lo que ya se llevó la página anterior.
        if idx > 0 {
            let mut prev = (*self.page_blocks(idx - 1)).clone();
            if reflow::join_pages(&mut prev, &blocks, &style) {
                reflow::drop_joined(&mut blocks);
            }
        }
        if idx + 1 < self.page_count() {
            let next = self.page_blocks(idx + 1);
            reflow::join_pages(&mut blocks, &next, &style);
        }
        let mut cache = self.reflow.borrow_mut();
        cache.parts.retain(|p, _| p.abs_diff(idx) <= KEEP);
        cache.blocks.retain(|p, _| p.abs_diff(idx) <= KEEP);
        blocks
    }

    fn page_blocks(&self, idx: usize) -> Rc<Vec<Block>> {
        if let Some(b) = self.reflow.borrow().blocks.get(&idx) {
            return b.clone();
        }
        let style = self.body_style();
        let parts = self.page_parts(idx);
        // Las cabeceras se repiten en las páginas de al lado, o en las
        // alternas (izquierda y derecha de un libro).
        let n = self.page_count();
        let others: Vec<Rc<PageParts>> = [idx.wrapping_sub(2), idx.wrapping_sub(1), idx + 1, idx + 2].into_iter().filter(|&p| p < n).map(|p| self.page_parts(p)).collect();
        let others: Vec<&PageParts> = others.iter().map(|p| &**p).collect();
        let blocks = Rc::new(parts.blocks(&others, &style));
        self.reflow.borrow_mut().blocks.insert(idx, blocks.clone());
        blocks
    }

    /// El tamaño de letra más usado: el del texto normal.
    fn body_style(&self) -> BodyStyle {
        if let Some(s) = self.reflow.borrow().body {
            return s;
        }
        let mut sizes: HashMap<i32, usize> = HashMap::new();
        let (mut mono, mut total) = (0, 0);
        for p in self.sample_pages() {
            for (size, n, m) in self.page_parts(p).sizes() {
                *sizes.entry(size).or_default() += n;
                total += n;
                mono += if m { n } else { 0 };
            }
        }
        // Empate o casi: el mayor (el pequeño será de notas o tablas).
        let top = sizes.values().copied().max().unwrap_or(0);
        let size = sizes.iter().filter(|(_, n)| **n * 10 >= top * 9).map(|(s, _)| *s).max().unwrap_or(24);
        let s = BodyStyle { size: (size as f32 / 2.0).max(1.0), mono: mono * 2 > total };
        self.reflow.borrow_mut().body = Some(s);
        s
    }

    fn page_parts(&self, idx: usize) -> Rc<PageParts> {
        if let Some(p) = self.reflow.borrow().parts.get(&idx) {
            return p.clone();
        }
        let parts = Rc::new(PageParts::new(self.read_page(idx)));
        self.reflow.borrow_mut().parts.insert(idx, parts.clone());
        parts
    }

    fn to_view(&self, idx: usize) -> ToView {
        let (w, h) = self.page_size(idx);
        let at = |x: f64, y: f64| self.page_to_device(idx, w as f64, h as f64, x, y);
        const D: f64 = 1000.0;
        let (o, x, y) = (at(0.0, 0.0), at(D, 0.0), at(0.0, D));
        ToView { a: (x.0 - o.0) / D, b: (x.1 - o.1) / D, c: (y.0 - o.0) / D, d: (y.1 - o.1) / D, e: o.0, f: o.1 }
    }

    /// Las letras, los dibujos y los enlaces de una página.
    fn read_page(&self, idx: usize) -> PageInput {
        let (width, height) = self.page_size(idx);
        let page = self.page(idx);
        let mut input = PageInput { width, height, ..PageInput::default() };
        if page.is_null() || width <= 0.0 || height <= 0.0 {
            return input;
        }
        let view = self.to_view(idx);
        let mut background = false;
        unsafe {
            let n = sys::FPDFPage_CountObjects(page);
            let identity = sys::FS_MATRIX { a: 1.0, b: 0.0, c: 0.0, d: 1.0, e: 0.0, f: 0.0 };
            for i in 0..n {
                read_graphics(sys::FPDFPage_GetObject(page, i), &identity, 0, &mut |r, image| {
                    let r = view.rect(r[0], r[1], r[2], r[3]);
                    background |= image && r.w() * r.h() > 0.6 * width * height;
                    input.graphics.push(Graphic { rect: r, image });
                });
            }
        }
        let links = self.page_links(idx);
        let areas: Vec<Rect> = links.iter().map(|(_, r)| view.rect(r[0], r[1], r[2], r[3])).collect();
        input.links = links.into_iter().map(|(l, _)| l).collect::<Vec<Link>>();
        let (mut good, mut bad) = (0, 0);
        input.words = self
            .with_text_page(idx, |tp| unsafe { read_words(tp, &view, &areas, &mut good, &mut bad) })
            .unwrap_or_default();
        // Ilegible (sin Unicode o de lado), o una foto con cuatro letras: la
        // página entera como imagen.
        input.as_image = bad > 40 && bad > good || (good < 80 && background);
        input
    }
}

/// Los rectángulos (izquierda, arriba, derecha, abajo) de lo que dibuja un
/// objeto que no es texto, y si es una imagen.
unsafe fn read_graphics(obj: sys::FPDF_PAGEOBJECT, m: &sys::FS_MATRIX, depth: usize, found: &mut impl FnMut([f64; 4], bool)) {
    unsafe {
        if obj.is_null() {
            return;
        }
        let kind = sys::FPDFPageObj_GetType(obj) as u32;
        match kind {
            sys::FPDF_PAGEOBJ_FORM => {
                let mut f = sys::FS_MATRIX { a: 1.0, b: 0.0, c: 0.0, d: 1.0, e: 0.0, f: 0.0 };
                if depth > 5 || sys::FPDFPageObj_GetMatrix(obj, &mut f) == 0 {
                    return;
                }
                let t = concat(&f, m);
                for i in 0..sys::FPDFFormObj_CountObjects(obj).max(0) {
                    read_graphics(sys::FPDFFormObj_GetObject(obj, i as c_ulong), &t, depth + 1, found);
                }
                return;
            }
            sys::FPDF_PAGEOBJ_PATH => {
                let (mut fill, mut stroke) = (0, 0);
                if sys::FPDFPath_GetDrawMode(obj, &mut fill, &mut stroke) == 0 || (fill == 0 && stroke == 0) {
                    return;
                }
                // Un relleno blanco (o casi) es un fondo.
                let (mut r, mut g, mut b, mut a) = (0, 0, 0, 255);
                if stroke == 0 && sys::FPDFPageObj_GetFillColor(obj, &mut r, &mut g, &mut b, &mut a) != 0 && (a < 8 || r.min(g).min(b) > 245) {
                    return;
                }
            }
            sys::FPDF_PAGEOBJ_IMAGE | sys::FPDF_PAGEOBJ_SHADING => {}
            _ => return,
        }
        let (mut l, mut b, mut r, mut t) = (0f32, 0f32, 0f32, 0f32);
        if sys::FPDFPageObj_GetBounds(obj, &mut l, &mut b, &mut r, &mut t) == 0 {
            return;
        }
        let at = |x: f32, y: f32| ((m.a * x + m.c * y + m.e) as f64, (m.b * x + m.d * y + m.f) as f64);
        let p = [at(l, b), at(r, b), at(l, t), at(r, t)];
        let min = |f: fn(&(f64, f64)) -> f64| p.iter().map(f).fold(f64::MAX, f64::min);
        let max = |f: fn(&(f64, f64)) -> f64| p.iter().map(f).fold(f64::MIN, f64::max);
        found([min(|p| p.0), max(|p| p.1), max(|p| p.0), min(|p| p.1)], kind == sys::FPDF_PAGEOBJ_IMAGE);
    }
}

/// Primero `a` y luego `b`.
fn concat(a: &sys::FS_MATRIX, b: &sys::FS_MATRIX) -> sys::FS_MATRIX {
    sys::FS_MATRIX {
        a: a.a * b.a + a.b * b.c,
        b: a.a * b.b + a.b * b.d,
        c: a.c * b.a + a.d * b.c,
        d: a.c * b.b + a.d * b.d,
        e: a.e * b.a + a.f * b.c + b.e,
        f: a.e * b.b + a.f * b.d + b.f,
    }
}

/// Las palabras de la página. `good` y `bad`: letras que se pueden leer y
/// que no (sin Unicode, giradas).
unsafe fn read_words(tp: sys::FPDF_TEXTPAGE, view: &ToView, links: &[Rect], good: &mut usize, bad: &mut usize) -> Vec<Word> {
    unsafe {
        let n = sys::FPDFText_CountChars(tp);
        let mut out: Vec<Word> = Vec::new();
        // La palabra abierta es la última de `out`.
        let mut open = false;
        let mut glue = false;
        let mut font: (sys::FPDF_PAGEOBJECT, FontStyle) = (std::ptr::null_mut(), FontStyle::default());
        let mut style = FontStyle::default();
        let mut high: Option<u32> = None;
        // Tras un espacio que ha puesto PDFium.
        let mut guessed = false;
        for i in 0..n {
            let mut code = sys::FPDFText_GetUnicode(tp, i);
            match code {
                0xD800..=0xDBFF => {
                    high = Some(code);
                    continue;
                }
                0xDC00..=0xDFFF => {
                    let Some(h) = high.take() else { continue };
                    code = 0x10000 + ((h - 0xD800) << 10) + (code - 0xDC00);
                }
                _ => high = None,
            }
            let c = match code {
                // El guion con el que PDFium marca las palabras partidas.
                0x2 | 0xFFFE => '\u{AD}',
                0 | 0xFFFD | 0xFFFF => {
                    *bad += 1;
                    continue;
                }
                c => char::from_u32(c).unwrap_or(' '),
            };
            if c.is_whitespace() || c.is_control() || c == '\u{200B}' {
                // Los que añade PDFium donde ve un hueco se comprueban
                // después: con otra fuente en lugar de la del PDF, se
                // equivoca y parte palabras.
                guessed = open && c == ' ' && sys::FPDFText_IsGenerated(tp, i) == 1;
                open = guessed;
                continue;
            }
            if sys::FPDFText_HasUnicodeMapError(tp, i) == 1 {
                *bad += 1;
                open = false;
                continue;
            }
            let mut m = sys::FS_MATRIX { a: 1.0, b: 0.0, c: 0.0, d: 1.0, e: 0.0, f: 0.0 };
            sys::FPDFText_GetMatrix(tp, i, &mut m);
            let along = view.vector(m.a as f64, m.b as f64);
            if along.0 <= 0.0 || along.1.abs() > 0.2 * along.0 {
                // De lado o al revés.
                *bad += 1;
                open = false;
                continue;
            }
            let up = view.vector(m.c as f64, m.d as f64);
            let size = sys::FPDFText_GetFontSize(tp, i) as f32 * up.0.hypot(up.1);
            let (mut l, mut r, mut b, mut t) = (0.0, 0.0, 0.0, 0.0);
            let (mut ox, mut oy) = (0.0, 0.0);
            if sys::FPDFText_GetCharBox(tp, i, &mut l, &mut r, &mut b, &mut t) == 0 || sys::FPDFText_GetCharOrigin(tp, i, &mut ox, &mut oy) == 0 {
                continue;
            }
            let bx = view.rect(l, t, r, b);
            let (x, base) = view.point(ox, oy);
            let size = if (1.0..400.0).contains(&size) { size } else { bx.h().max(4.0) };
            // De ancho, lo que avanza la letra según el PDF (la caja holgada)
            // y no lo dibujado: si la fuente no va en el PDF, el sistema pone
            // otra con letras más anchas o más estrechas, y las palabras se
            // montarían o las columnas se tocarían.
            let mut loose = sys::FS_RECTF { left: 0.0, top: 0.0, right: 0.0, bottom: 0.0 };
            let (left, right) = if sys::FPDFText_GetLooseCharBox(tp, i, &mut loose) != 0 && loose.right > loose.left {
                let lb = view.rect(loose.left as f64, loose.top as f64, loose.right as f64, loose.bottom as f64);
                (lb.l, lb.r)
            } else {
                (x.min(bx.l), bx.r)
            };
            *good += 1;
            let obj = sys::FPDFText_GetTextObject(tp, i);
            if obj.is_null() || obj != font.0 {
                font = (obj, font_style(tp, i));
            }
            let (cx, cy) = ((bx.l + bx.r) / 2.0, base - 0.3 * size);
            let link = links.iter().position(|k| cx >= k.l && cx <= k.r && cy >= k.t && cy <= k.b);
            if std::mem::take(&mut guessed) && out.last().is_some_and(|w| left - w.r > 0.05 * size) {
                open = false;
            }
            if open && let Some(w) = out.last_mut() {
                // Otra línea, o lejos: otra palabra.
                let em = w.size.max(size);
                let far = (base - w.base).abs() > 0.6 * em || left - w.r > 0.9 * em || left < w.l - 0.3 * em;
                // La misma letra dibujada dos veces (negrita falsa).
                if !far && (left - w.l).abs() < 0.1 * em && w.text.chars().count() == 1 && w.text.starts_with(c) && !c.is_ascii_digit() {
                    w.bold = true;
                    continue;
                }
                let same = style == font.1 && (w.size - size).abs() < 0.05 * em && (w.base - base).abs() < 0.05 * em && w.link == link;
                if !far && same {
                    w.text.push(c);
                    w.r = w.r.max(right);
                    w.t = w.t.min(bx.t);
                    w.b = w.b.max(bx.b);
                    continue;
                }
                glue = !far;
            }
            style = font.1;
            out.push(Word {
                text: c.to_string(),
                l: left,
                r: right.max(left),
                t: bx.t,
                b: bx.b,
                base,
                size,
                bold: style.bold,
                italic: style.italic,
                mono: style.mono,
                math: style.math,
                glue: open && glue,
                link,
            });
            open = true;
        }
        out
    }
}
