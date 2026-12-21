//! Modo lectura: convierte lo que hay en una página (letras con su sitio y
//! su tipo, e imágenes) en bloques seguidos (títulos, párrafos, listas,
//! código, imágenes) que se pueden colocar en una pantalla estrecha.
//!
//! Un PDF no guarda párrafos ni columnas, solo letras en un punto: aquí se
//! deducen. Lo que no se puede recolocar sin estropearlo (figuras, tablas,
//! fórmulas) sale como imagen: el trozo de página que ocupa.
//!
//! Este módulo no usa PDFium (lo lee `pdfium::document::reflow`), así se
//! prueba con páginas inventadas. Coordenadas: puntos desde la esquina de
//! arriba a la izquierda de la página tal como se ve.

use crate::pdfium::Link;

/// Un trozo de texto sin espacios y con el mismo estilo.
#[derive(Debug, Clone, Default)]
pub struct Word {
    pub text: String,
    /// Izquierda y derecha, y lo que ocupa de alto lo dibujado.
    pub l: f32,
    pub r: f32,
    pub t: f32,
    pub b: f32,
    /// Línea base y tamaño de la letra.
    pub base: f32,
    pub size: f32,
    pub bold: bool,
    pub italic: bool,
    pub mono: bool,
    /// De una fuente de símbolos matemáticos.
    pub math: bool,
    /// Pegado al anterior (sin espacio): cambia el estilo a media palabra.
    pub glue: bool,
    /// Posición en `PageInput::links`.
    pub link: Option<usize>,
}

/// Lo leído de una página.
#[derive(Debug, Clone, Default)]
pub struct PageInput {
    pub width: f32,
    pub height: f32,
    pub words: Vec<Word>,
    /// Lo dibujado que no es texto: trazos, rellenos e imágenes.
    pub graphics: Vec<Graphic>,
    pub links: Vec<Link>,
    /// El texto no se puede leer (sin Unicode, girado…) o no hay, y la
    /// página tiene algo dibujado: se muestra entera como imagen.
    pub as_image: bool,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Graphic {
    pub rect: Rect,
    /// Una imagen (si no, un trazo o un relleno).
    pub image: bool,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Rect {
    pub l: f32,
    pub t: f32,
    pub r: f32,
    pub b: f32,
}

impl Rect {
    pub fn new(l: f32, t: f32, r: f32, b: f32) -> Rect {
        Rect { l, t, r, b }
    }
    pub fn w(&self) -> f32 {
        self.r - self.l
    }
    pub fn h(&self) -> f32 {
        self.b - self.t
    }
    fn union(&self, o: &Rect) -> Rect {
        Rect { l: self.l.min(o.l), t: self.t.min(o.t), r: self.r.max(o.r), b: self.b.max(o.b) }
    }
    fn grow(&self, d: f32) -> Rect {
        Rect { l: self.l - d, t: self.t - d, r: self.r + d, b: self.b + d }
    }
    fn contains(&self, x: f32, y: f32) -> bool {
        x >= self.l && x <= self.r && y >= self.t && y <= self.b
    }
    fn center(&self) -> (f32, f32) {
        ((self.l + self.r) / 2.0, (self.t + self.b) / 2.0)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BlockKind {
    /// Título, de 1 (el mayor) a 3.
    Heading(u8),
    Paragraph,
    /// Elemento de una lista: su marca va en `Block::marker`.
    ListItem,
    /// Texto de ancho fijo, con sus saltos de línea.
    Code,
    /// El trozo de página de `Block::rect`, como imagen.
    Image,
}

/// Texto seguido con el mismo estilo.
#[derive(Debug, Clone, PartialEq)]
pub struct Span {
    pub text: String,
    pub bold: bool,
    pub italic: bool,
    pub superscript: bool,
    pub link: Option<Link>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Block {
    pub kind: BlockKind,
    pub spans: Vec<Span>,
    /// «•», «1.», «a)»…
    pub marker: String,
    /// Sangría de una lista dentro de otra.
    pub indent: u8,
    /// Letra más pequeña que la del texto: notas, pies de figura…
    pub small: bool,
    pub rect: Rect,
}

impl Block {
    fn image(rect: Rect) -> Block {
        Block { kind: BlockKind::Image, spans: Vec::new(), marker: String::new(), indent: 0, small: false, rect }
    }

    pub fn text(&self) -> String {
        self.spans.iter().map(|s| s.text.as_str()).collect()
    }
}

// ---------------------------------------------------------------------------
// Trozos de línea
// ---------------------------------------------------------------------------

/// Palabras seguidas en la misma línea, sin huecos grandes, o una figura.
#[derive(Debug, Clone)]
struct Item {
    rect: Rect,
    base: f32,
    size: f32,
    words: Vec<Word>,
    figure: bool,
}

/// Franja vertical de una línea: más justa que la caja de la letra, para que
/// dos líneas muy juntas no se toquen.
fn band(base: f32, size: f32) -> (f32, f32) {
    (base - 0.72 * size, base + 0.05 * size)
}

/// Cuánto se solapan dos franjas, respecto a la más baja.
fn band_overlap(a: (f32, f32), b: (f32, f32)) -> f32 {
    let o = a.1.min(b.1) - a.0.max(b.0);
    o / (a.1 - a.0).min(b.1 - b.0).max(0.1)
}

impl Item {
    fn figure(rect: Rect) -> Item {
        Item { rect, base: rect.b, size: rect.h(), words: Vec::new(), figure: true }
    }

    fn band(&self) -> (f32, f32) {
        if self.figure { (self.rect.t, self.rect.b) } else { band(self.base, self.size) }
    }

    fn chars(&self) -> usize {
        self.words.iter().map(|w| w.text.chars().count()).sum()
    }

    fn text(&self) -> String {
        let mut s = String::new();
        for (i, w) in self.words.iter().enumerate() {
            if i > 0 && !w.glue {
                s.push(' ');
            }
            s.push_str(&w.text);
        }
        s
    }

    /// Línea base y tamaño: los de la mayoría de las letras.
    fn measure(&mut self) {
        let mut sizes: Vec<(f32, f32, usize)> = Vec::new();
        // Lo de ancho fijo suele ir algo más pequeño: manda el resto.
        let plain: usize = self.words.iter().filter(|w| !w.mono).map(|w| w.text.chars().count()).sum();
        let skip_mono = plain * 5 >= self.chars();
        for w in self.words.iter().filter(|w| !(skip_mono && w.mono)) {
            let n = w.text.chars().count();
            match sizes.iter_mut().find(|(s, b, _)| (s - w.size).abs() < 0.3 && (b - w.base).abs() < 0.12 * w.size) {
                Some(e) => e.2 += n,
                None => sizes.push((w.size, w.base, n)),
            }
        }
        if let Some(&(s, b, _)) = sizes.iter().max_by_key(|e| e.2) {
            self.size = s;
            self.base = b;
        }
    }
}

/// Hueco entre dos palabras, en tamaños de letra, a partir del que son trozos
/// distintos. Entre dos columnas estrechas puede haber solo uno; las líneas
/// justificadas con espacios así de anchos se vuelven a juntar en su fila.
const SPLIT_GAP: f32 = 0.7;

/// Junta las palabras en trozos de línea. Un hueco grande separa: columnas,
/// celdas de una tabla…
fn fragments(mut words: Vec<Word>) -> Vec<Item> {
    words.sort_by(|a, b| a.l.total_cmp(&b.l).then(a.base.total_cmp(&b.base)));
    let mut out: Vec<Item> = Vec::new();
    for w in words {
        let wb = band(w.base, w.size);
        let mut best: Option<(usize, f32)> = None;
        for (i, f) in out.iter().enumerate() {
            let em = f.size.max(w.size);
            let gap = w.l - f.rect.r;
            if gap < -0.6 * em || gap > SPLIT_GAP * em || band_overlap(f.band(), wb) < 0.5 {
                continue;
            }
            if best.is_none_or(|(_, g)| gap.abs() < g) {
                best = Some((i, gap.abs()));
            }
        }
        let rect = Rect::new(w.l, w.t, w.r, w.b);
        match best {
            Some((i, _)) => {
                let f = &mut out[i];
                f.rect = f.rect.union(&rect);
                // La franja es la de la palabra más larga (no la de un
                // superíndice ni la de una letra capital).
                let longest = f.words.iter().map(|x| x.text.chars().count()).max().unwrap_or(0);
                let n = w.text.chars().count();
                if n > longest || (n == longest && w.size < f.size && longest < 2) {
                    f.base = w.base;
                    f.size = w.size;
                }
                f.words.push(w);
            }
            None => out.push(Item { rect, base: w.base, size: w.size, words: vec![w], figure: false }),
        }
    }
    for f in &mut out {
        f.measure();
    }
    out
}

// ---------------------------------------------------------------------------
// Figuras
// ---------------------------------------------------------------------------

/// Lado de las casillas con las que se agrupa lo dibujado, en puntos.
const CELL: f32 = 4.0;
/// Lado menor de una figura: menos son viñetas, adornos o líneas.
const MIN_FIGURE: f32 = 24.0;

/// Las zonas con dibujos (sin fondos de página ni líneas sueltas).
fn drawn_areas(graphics: &[Graphic], width: f32, height: f32) -> Vec<Rect> {
    let page = width * height;
    let (cols, rows) = ((width / CELL).ceil() as usize + 1, (height / CELL).ceil() as usize + 1);
    if graphics.is_empty() || cols * rows > 4_000_000 {
        return Vec::new();
    }
    let mut grid = vec![false; cols * rows];
    for g in graphics.iter().map(|g| g.rect) {
        let g = Rect::new(g.l.max(0.0), g.t.max(0.0), g.r.min(width), g.b.min(height));
        if g.w() < 0.0 || g.h() < 0.0 || g.w() * g.h() > 0.8 * page {
            continue;
        }
        for y in (g.t / CELL) as usize..=((g.b / CELL) as usize).min(rows - 1) {
            for x in (g.l / CELL) as usize..=((g.r / CELL) as usize).min(cols - 1) {
                grid[y * cols + x] = true;
            }
        }
    }
    // Casillas ocupadas que se tocan (o casi).
    let mut out = Vec::new();
    let mut stack = Vec::new();
    for start in 0..grid.len() {
        if !grid[start] {
            continue;
        }
        grid[start] = false;
        stack.push(start);
        let (mut x0, mut x1, mut y0, mut y1) = (cols, 0, rows, 0);
        while let Some(c) = stack.pop() {
            let (x, y) = (c % cols, c / cols);
            (x0, x1, y0, y1) = (x0.min(x), x1.max(x), y0.min(y), y1.max(y));
            for ny in y.saturating_sub(2)..=(y + 2).min(rows - 1) {
                for nx in x.saturating_sub(2)..=(x + 2).min(cols - 1) {
                    let n = ny * cols + nx;
                    if grid[n] {
                        grid[n] = false;
                        stack.push(n);
                    }
                }
            }
        }
        let r = Rect::new(x0 as f32 * CELL, y0 as f32 * CELL, ((x1 + 1) as f32 * CELL).min(width), ((y1 + 1) as f32 * CELL).min(height));
        if r.w() >= MIN_FIGURE && r.h() >= MIN_FIGURE && r.w() * r.h() < 0.8 * page {
            out.push(r);
        }
    }
    out
}

/// Empieza como el pie de una figura o de una tabla.
fn is_caption(text: &str) -> bool {
    let t = text.trim_start().to_lowercase();
    ["fig", "tabl", "tab.", "gráf", "graf", "cuadro", "ilustr", "imagen", "image", "chart", "abb", "quadro", "esquema"].iter().any(|p| t.starts_with(p))
        && t.chars().take(24).any(|c| c.is_ascii_digit())
}

/// Las figuras de la página. Quita de `items` el texto que llevan dentro
/// (los rótulos de un gráfico, las celdas de una tabla con bordes).
fn take_figures(items: &mut Vec<Item>, graphics: &[Graphic], width: f32, height: f32) -> Vec<Rect> {
    let mut out: Vec<Rect> = Vec::new();
    for area in drawn_areas(graphics, width, height) {
        let inside: Vec<usize> = (0..items.len())
            .filter(|&i| {
                let (x, y) = items[i].rect.center();
                area.contains(x, y)
            })
            .collect();
        // Un recuadro con texto seguido (un aviso, un ejemplo, un fondo de
        // color): cuenta el texto, no el recuadro.
        let total: usize = inside.iter().map(|&i| items[i].chars()).sum();
        let prose: usize = inside.iter().filter(|&&i| items[i].rect.w() >= 0.5 * area.w() && items[i].words.len() >= 4).map(|&i| items[i].chars()).sum();
        if total > 0 && prose * 2 >= total {
            continue;
        }
        // Uno o dos rectángulos con texto dentro (una orden, un rótulo).
        let drawn: Vec<&Graphic> = graphics.iter().filter(|g| area.contains(g.rect.center().0, g.rect.center().1)).collect();
        if total > 0 && drawn.len() <= 4 && !drawn.iter().any(|g| g.image) {
            continue;
        }
        // Los rótulos que asoman (los de los ejes) van con la figura.
        let mut rect = area;
        let near = area.grow(12.0);
        let mut gone = inside;
        for (i, it) in items.iter().enumerate() {
            let (x, y) = it.rect.center();
            if !gone.contains(&i) && near.contains(x, y) && it.words.len() <= 5 && it.chars() <= 32 && !is_caption(&it.text()) {
                gone.push(i);
            }
        }
        for &i in &gone {
            rect = rect.union(&items[i].rect);
        }
        gone.sort_unstable();
        for i in gone.into_iter().rev() {
            items.remove(i);
        }
        out.push(rect);
    }
    // Figuras que se pisan: una sola.
    let mut i = 0;
    while i < out.len() {
        let hit = (i + 1..out.len()).find(|&j| out[i].l < out[j].r && out[j].l < out[i].r && out[i].t < out[j].b && out[j].t < out[i].b);
        match hit {
            Some(j) => {
                let o = out.remove(j);
                out[i] = out[i].union(&o);
                i = 0;
            }
            None => i += 1,
        }
    }
    out
}

// ---------------------------------------------------------------------------
// Página
// ---------------------------------------------------------------------------

/// Una fila de arriba o de abajo de la página: puede ser una cabecera o un
/// pie que se repite.
#[derive(Debug, Clone)]
struct MarginRow {
    /// El texto sin mayúsculas ni números (cambia el de la página).
    key: String,
    y: f32,
    /// Es solo el número de la página.
    number: bool,
    /// La de más afuera y separada del texto: tiene pinta de cabecera.
    apart: bool,
}

/// Una página ya en trozos de línea y figuras, antes de ordenarla.
#[derive(Debug, Clone, Default)]
pub struct PageParts {
    width: f32,
    height: f32,
    items: Vec<Item>,
    links: Vec<Link>,
    margins: Vec<MarginRow>,
    as_image: bool,
}

impl PageParts {
    pub fn new(input: PageInput) -> PageParts {
        let (width, height) = (input.width, input.height);
        if input.as_image {
            return PageParts { width, height, as_image: true, ..PageParts::default() };
        }
        let mut items = fragments(input.words);
        let figures = take_figures(&mut items, &input.graphics, width, height);
        let margins = margin_rows(&items, height);
        items.extend(figures.into_iter().map(Item::figure));
        PageParts { width, height, items, links: input.links, margins, as_image: false }
    }

    /// Letras de cada tamaño (redondeado a medio punto) y cuántas son de
    /// ancho fijo.
    pub fn sizes(&self) -> impl Iterator<Item = (i32, usize, bool)> + '_ {
        self.items.iter().flat_map(|i| &i.words).map(|w| ((w.size * 2.0).round() as i32, w.text.chars().count(), w.mono))
    }

    /// La página con las cabeceras y pies que se repiten en `others` (las
    /// páginas de al lado) y el número de página quitados, en bloques.
    pub fn blocks(&self, others: &[&PageParts], style: &BodyStyle) -> Vec<Block> {
        if self.as_image {
            return vec![Block::image(Rect::new(0.0, 0.0, self.width, self.height))];
        }
        // Con el mismo texto que las de al lado; o en el mismo sitio que las
        // suyas y separada, aunque diga otra cosa (el título del capítulo).
        let repeated = |m: &MarginRow| {
            m.number
                || others.iter().any(|o| o.margins.iter().any(|n| n.key == m.key && (n.y - m.y).abs() < 8.0))
                || (m.apart && others.iter().filter(|o| o.margins.iter().any(|n| n.apart && (n.y - m.y).abs() < 1.5)).count() >= 2)
        };
        let drop: Vec<f32> = self.margins.iter().filter(|m| repeated(m)).map(|m| m.y).collect();
        let items: Vec<Item> = self.items.iter().filter(|i| i.figure || !(in_margin(i.base, self.height) && drop.iter().any(|y| (y - i.base).abs() < 0.5 * i.size))).cloned().collect();
        let mut out = Vec::new();
        for region in reading_order(items, 0) {
            Region { page: self, style }.blocks(region, &mut out);
        }
        join_split(&mut out, style);
        out
    }
}

/// La letra del texto normal del documento.
#[derive(Debug, Clone, Copy)]
pub struct BodyStyle {
    pub size: f32,
    /// Casi todo va en ancho fijo: entonces no es código.
    pub mono: bool,
}

fn in_margin(y: f32, height: f32) -> bool {
    y < 0.16 * height || y > 0.86 * height
}

/// Las dos primeras y las dos últimas filas, si están en los márgenes.
fn margin_rows(items: &[Item], height: f32) -> Vec<MarginRow> {
    let rows = rows_of(items.iter().filter(|i| !i.figure).cloned().collect());
    let n = rows.len();
    let mut out = Vec::new();
    for (k, row) in rows.iter().enumerate() {
        if (k >= 2 && k + 2 < n) || !in_margin(row.base, height) {
            continue;
        }
        let text: Vec<String> = row.parts.iter().map(Item::text).collect();
        let text = text.join(" ");
        let mut key = String::new();
        for c in text.to_lowercase().chars() {
            match c {
                '0'..='9' if key.ends_with('#') => {}
                '0'..='9' => key.push('#'),
                c if c.is_whitespace() => {}
                c => key.push(c),
            }
        }
        // El número solo cuenta en la fila de más afuera.
        let number = (k == 0 || k + 1 == n) && n > 1 && is_page_number(&text);
        let next = if k == 0 { rows.get(1) } else { rows.get(k.wrapping_sub(1)) };
        let apart = (k == 0 || k + 1 == n) && next.is_some_and(|r| (r.base - row.base).abs() > 1.9 * row.size.max(r.size));
        out.push(MarginRow { key, y: row.base, number, apart });
    }
    out
}

/// «12», «- 12 -», «Página 3 de 10», «iv», «3/10»…
fn is_page_number(text: &str) -> bool {
    let t = text.to_lowercase();
    let words: Vec<&str> = t.split(|c: char| !c.is_alphanumeric()).filter(|w| !w.is_empty()).collect();
    let is_num = |w: &str| w.len() <= 4 && w.bytes().all(|b| b.is_ascii_digit());
    let is_roman = |w: &str| w.len() <= 6 && w.bytes().all(|b| b"ivxlc".contains(&b));
    let name = |w: &str| matches!(w, "page" | "página" | "pagina" | "pág" | "pag" | "seite" | "p" | "de" | "of" | "von" | "sur" | "di" | "d");
    match words.as_slice() {
        [w] => is_num(w) || is_roman(w),
        ws => ws.len() <= 5 && ws.iter().any(|w| is_num(w)) && ws.iter().all(|w| is_num(w) || name(w)),
    }
}

// ---------------------------------------------------------------------------
// Orden de lectura
// ---------------------------------------------------------------------------

/// Un hueco vertical que parte la página en columnas.
struct Gutter {
    x: f32,
}

/// ¿Es texto en columna? Sus líneas llenan la mayor parte del ancho (en una
/// tabla, las celdas no).
fn fills_column(items: &[&Item]) -> bool {
    let text: Vec<&&Item> = items.iter().filter(|i| !i.figure).collect();
    if text.is_empty() {
        return true;
    }
    // El código con comentarios al lado parece dos columnas.
    if text.iter().filter(|i| i.words.iter().all(|w| w.mono)).count() * 2 > text.len() {
        return false;
    }
    let l = text.iter().map(|i| i.rect.l).fold(f32::MAX, f32::min);
    let r = text.iter().map(|i| i.rect.r).fold(f32::MIN, f32::max);
    let mut w: Vec<f32> = text.iter().map(|i| i.rect.w()).collect();
    w.sort_by(f32::total_cmp);
    let size = text.iter().map(|i| i.size).sum::<f32>() / text.len() as f32;
    r - l >= 8.0 * size && w[w.len() / 2] >= 0.55 * (r - l)
}

fn find_gutter(items: &[Item]) -> Option<Gutter> {
    if items.len() < 8 {
        return None;
    }
    let l = items.iter().map(|i| i.rect.l).fold(f32::MAX, f32::min);
    let r = items.iter().map(|i| i.rect.r).fold(f32::MIN, f32::max);
    let mut best: Option<(f32, f32)> = None;
    let mut x = l + 0.12 * (r - l);
    while x < r - 0.12 * (r - l) {
        let left: Vec<&Item> = items.iter().filter(|i| i.rect.r <= x).collect();
        let right: Vec<&Item> = items.iter().filter(|i| i.rect.l >= x).collect();
        let crossing = items.len() - left.len() - right.len();
        if left.len() >= 4 && right.len() >= 4 {
            let gap = right.iter().map(|i| i.rect.l).fold(f32::MAX, f32::min) - left.iter().map(|i| i.rect.r).fold(f32::MIN, f32::max);
            // Líneas de la izquierda con otra a su derecha.
            let paired = left.iter().filter(|a| right.iter().any(|b| band_overlap(a.band(), b.band()) > 0.2)).count();
            let score = paired as f32 - 2.0 * crossing as f32 + gap.min(40.0) / 100.0;
            if gap >= 6.0 && paired >= 4 && crossing * 2 <= left.len() + right.len() && best.is_none_or(|(_, s)| score > s) && fills_column(&left) && fills_column(&right) {
                best = Some((x, score));
            }
        }
        x += 2.0;
    }
    best.map(|(x, _)| Gutter { x })
}

/// Los trozos de la página en el orden en que se leen, separados por
/// columnas y por lo que las cruza (títulos, figuras anchas).
fn reading_order(mut items: Vec<Item>, depth: usize) -> Vec<Vec<Item>> {
    items.sort_by(|a, b| a.band().0.total_cmp(&b.band().0));
    let Some(g) = (if depth < 4 { find_gutter(&items) } else { None }) else {
        return if items.is_empty() { Vec::new() } else { vec![items] };
    };
    let mut out: Vec<Vec<Item>> = Vec::new();
    let mut across: Vec<Item> = Vec::new();
    let (mut left, mut right): (Vec<Item>, Vec<Item>) = (Vec::new(), Vec::new());
    let flush = |left: &mut Vec<Item>, right: &mut Vec<Item>, across: &mut Vec<Item>, out: &mut Vec<Vec<Item>>| {
        if left.len() < 2 || right.len() < 2 {
            across.append(left);
            across.append(right);
            return;
        }
        if !across.is_empty() {
            out.push(std::mem::take(across));
        }
        out.extend(reading_order(std::mem::take(left), depth + 1));
        out.extend(reading_order(std::mem::take(right), depth + 1));
    };
    for i in items {
        if i.rect.r <= g.x {
            left.push(i);
        } else if i.rect.l >= g.x {
            right.push(i);
        } else {
            flush(&mut left, &mut right, &mut across, &mut out);
            across.push(i);
        }
    }
    flush(&mut left, &mut right, &mut across, &mut out);
    if !across.is_empty() {
        across.sort_by(|a, b| a.band().0.total_cmp(&b.band().0));
        out.push(across);
    }
    out
}

// ---------------------------------------------------------------------------
// Filas y líneas
// ---------------------------------------------------------------------------

/// Trozos a la misma altura, de izquierda a derecha.
#[derive(Debug, Clone)]
struct Row {
    parts: Vec<Item>,
    base: f32,
    size: f32,
    rect: Rect,
}

fn rows_of(mut items: Vec<Item>) -> Vec<Row> {
    items.sort_by(|a, b| a.base.total_cmp(&b.base).then(a.rect.l.total_cmp(&b.rect.l)));
    let mut rows: Vec<Row> = Vec::new();
    for i in items {
        let ib = i.band();
        let row = rows.iter_mut().rev().take(4).find(|r| band_overlap(band(r.base, r.size), ib) >= 0.5 && r.parts.iter().all(|p| i.rect.l >= p.rect.r - 1.0 || i.rect.r <= p.rect.l + 1.0));
        match row {
            Some(r) => {
                if i.chars() > r.parts.iter().map(Item::chars).max().unwrap_or(0) {
                    r.base = i.base;
                    r.size = i.size;
                }
                r.rect = r.rect.union(&i.rect);
                r.parts.push(i);
            }
            None => rows.push(Row { base: i.base, size: i.size, rect: i.rect, parts: vec![i] }),
        }
    }
    for r in &mut rows {
        r.parts.sort_by(|a, b| a.rect.l.total_cmp(&b.rect.l));
    }
    rows.sort_by(|a, b| a.base.total_cmp(&b.base));
    rows
}

/// Una línea de texto de una columna.
#[derive(Debug, Clone)]
struct Line {
    words: Vec<Word>,
    rect: Rect,
    base: f32,
    size: f32,
    /// Marca de lista del principio (ya fuera de `words`) y dónde está.
    marker: Option<(String, f32)>,
    /// De un índice: va sola, sin juntarse con la siguiente.
    alone: bool,
}

impl Line {
    fn of(row: Row) -> Line {
        let mut words: Vec<Word> = Vec::new();
        for (k, mut p) in row.parts.into_iter().enumerate() {
            if k > 0 && let Some(w) = p.words.first_mut() {
                w.glue = false;
            }
            words.append(&mut p.words);
        }
        join_spaced(&mut words);
        // Letra capital: pegada a su palabra.
        if words.len() > 1 && words[0].text.chars().count() == 1 && words[0].size > 1.7 * words[1].size && words[0].text.chars().all(char::is_alphabetic) {
            words[1].glue = true;
        }
        let mut line = Line { words, rect: row.rect, base: row.base, size: row.size, marker: None, alone: false };
        line.take_leader();
        line.take_marker();
        line
    }

    fn text(&self) -> String {
        let mut s = String::new();
        for (i, w) in self.words.iter().enumerate() {
            if i > 0 && !w.glue {
                s.push(' ');
            }
            s.push_str(&w.text);
        }
        s
    }

    fn chars(&self) -> usize {
        self.words.iter().map(|w| w.text.chars().count()).sum()
    }

    fn share(&self, f: impl Fn(&Word) -> bool) -> f32 {
        let n: usize = self.words.iter().filter(|w| f(w)).map(|w| w.text.chars().count()).sum();
        n as f32 / self.chars().max(1) as f32
    }

    fn bold(&self) -> bool {
        self.share(|w| w.bold) > 0.9
    }

    /// Los puntos que llevan al número de página en un índice
    /// («Introducción ........ 5»): se quedan en «…».
    fn take_leader(&mut self) {
        let dots = |w: &Word| w.text.chars().all(|c| matches!(c, '.' | '·' | '…' | '_'));
        let mut k = 0;
        while k < self.words.len() {
            let mut e = k;
            let mut n = 0;
            while e < self.words.len() && dots(&self.words[e]) {
                n += self.words[e].text.chars().map(|c| if c == '…' { 3 } else { 1 }).sum::<usize>();
                e += 1;
            }
            if n >= 5 {
                self.words[k].text = "…".into();
                self.words.drain(k + 1..e);
                self.alone = true;
            } else if !dots(&self.words[k]) {
                // Pegados a la palabra: «Introducción.......5».
                let t = &self.words[k].text;
                if let Some(at) = t.find(".....") {
                    let head = t[..at].to_string();
                    let tail = t[at..].trim_start_matches('.').to_string();
                    self.words[k].text = format!("{head} … {tail}").trim_end().to_string();
                    self.alone = true;
                }
            }
            k += 1;
        }
    }

    fn take_marker(&mut self) {
        let Some(first) = self.words.first() else { return };
        let c = first.text.chars().next().unwrap_or(' ');
        let bullet = matches!(c, '•' | '◦' | '▪' | '▫' | '‣' | '●' | '○' | '■' | '□' | '➢' | '➤' | '❖' | '✓' | '✔' | '\u{25B6}' | '\u{25BA}' | '\u{F000}'..='\u{F0FF}');
        let dash = matches!(first.text.as_str(), "-" | "–" | "—" | "*" | "·") && self.words.len() > 1 && !self.words[1].glue;
        let l = first.l;
        if bullet || dash {
            let shown = match c {
                '\u{F000}'..='\u{F0FF}' | '●' | '·' | '*' => "•".to_string(),
                c => c.to_string(),
            };
            let rest: String = first.text.chars().skip(1).collect();
            if rest.is_empty() {
                if self.words.len() < 2 {
                    return;
                }
                self.words.remove(0);
            } else {
                self.words[0].text = rest;
            }
            self.words[0].glue = false;
            self.marker = Some((shown, l));
        } else if self.words.len() > 1 && !self.words[1].glue && is_number_marker(&first.text) {
            let m = self.words.remove(0);
            self.marker = Some((m.text, l));
        }
    }

    fn center(&self) -> f32 {
        (self.rect.l + self.rect.r) / 2.0
    }

    /// Dónde empieza la línea, con la marca de lista si tiene.
    fn left(&self) -> f32 {
        self.marker.as_ref().map_or(self.rect.l, |m| m.1)
    }

    /// Dónde empieza el texto, sin la marca.
    fn text_left(&self) -> f32 {
        self.words.first().map_or(self.rect.l, |w| w.l)
    }
}

/// Texto con las letras separadas («T Í T U L O»), que PDFium da letra a
/// letra: se unen las que están a la distancia normal en esa línea.
fn join_spaced(words: &mut [Word]) {
    // (Sin contar los puntos de relleno de un índice.)
    let letters: Vec<usize> = words.iter().filter(|w| w.text.chars().any(char::is_alphanumeric)).map(|w| w.text.chars().count()).collect();
    if letters.len() < 8 || letters.iter().filter(|n| **n == 1).count() * 10 < letters.len() * 6 {
        return;
    }
    let mut gaps: Vec<f32> = words.windows(2).map(|w| w[1].l - w[0].r).collect();
    gaps.sort_by(f32::total_cmp);
    let limit = gaps[gaps.len() / 2].max(0.0) * 1.8 + 0.05 * words[0].size;
    for i in 1..words.len() {
        if words[i].l - words[i - 1].r <= limit {
            words[i].glue = true;
        }
    }
}

/// «1.», «1)», «(1)», «a)», «iv.», «[12]»: la marca de una lista numerada.
fn is_number_marker(t: &str) -> bool {
    let inner = match (t.chars().next(), t.chars().last()) {
        (Some('('), Some(')')) | (Some('['), Some(']')) if t.len() > 2 => &t[1..t.len() - 1],
        (_, Some('.' | ')')) if t.len() > 1 => &t[..t.len() - 1],
        _ => return false,
    };
    let digits = inner.len() <= 3 && inner.bytes().all(|b| b.is_ascii_digit());
    let roman = inner.len() <= 5 && inner.bytes().all(|b| b"ivxIVX".contains(&b));
    let letter = inner.len() == 1 && inner.bytes().all(|b| b.is_ascii_alphabetic());
    digits || roman || letter
}

// ---------------------------------------------------------------------------
// Bloques
// ---------------------------------------------------------------------------

struct Region<'a> {
    page: &'a PageParts,
    style: &'a BodyStyle,
}

/// Lo que hay en una columna, de arriba abajo.
enum Part {
    Line(Line),
    Picture(Rect),
}

impl Region<'_> {
    fn blocks(&self, items: Vec<Item>, out: &mut Vec<Block>) {
        let (figures, text): (Vec<Item>, Vec<Item>) = items.into_iter().partition(|i| i.figure);
        let mut parts: Vec<(f32, Part)> = figures.into_iter().map(|f| (f.rect.t, Part::Picture(f.rect))).collect();
        parts.extend(self.lines(rows_of(text)));
        parts.sort_by(|a, b| a.0.total_cmp(&b.0));
        self.paragraphs(parts.into_iter().map(|p| p.1).collect(), out);
    }

    /// Las filas, en líneas; las que forman una tabla o una fórmula, en una
    /// imagen.
    fn lines(&self, mut rows: Vec<Row>) -> Vec<(f32, Part)> {
        // La marca de una lista puede estar lejos de su texto.
        for r in &mut rows {
            if r.parts.len() > 1 && r.parts[0].words.len() == 1 && r.parts[1].rect.l - r.parts[0].rect.r < 5.0 * r.size {
                let t = &r.parts[0].words[0].text;
                if is_number_marker(t) || (t.chars().count() == 1 && !t.chars().all(char::is_alphanumeric)) {
                    let mut next = r.parts.remove(1);
                    next.words[0].glue = false;
                    r.parts[0].rect = r.parts[0].rect.union(&next.rect);
                    r.parts[0].words.append(&mut next.words);
                }
            }
        }
        drop_line_numbers(&mut rows);
        let formula = formula_rows(&rows, self.style.size);
        let mut out = Vec::new();
        let mut i = 0;
        while i < rows.len() {
            if let Some(n) = table_at(&rows[i..]) {
                let rect = rows[i..i + n].iter().map(|r| r.rect).reduce(|a, b| a.union(&b)).expect("hay filas");
                out.push((rect.t, Part::Picture(self.padded(rect))));
                i += n;
                continue;
            }
            if formula[i] {
                let n = formula[i..].iter().take_while(|f| **f).count();
                let rect = rows[i..i + n].iter().map(|r| r.rect).reduce(|a, b| a.union(&b)).expect("hay filas");
                out.push((rect.t, Part::Picture(self.padded(rect))));
                i += n;
                continue;
            }
            let toc = is_toc_row(&rows[i]);
            let mut line = Line::of(rows[i].clone());
            line.alone |= toc;
            if !line.words.is_empty() {
                out.push((band(line.base, line.size).0, Part::Line(line)));
            }
            i += 1;
        }
        out
    }

    fn padded(&self, r: Rect) -> Rect {
        let g = r.grow(4.0);
        Rect::new(g.l.max(0.0), g.t.max(0.0), g.r.min(self.page.width), g.b.min(self.page.height))
    }

    fn paragraphs(&self, parts: Vec<Part>, out: &mut Vec<Block>) {
        let lines: Vec<&Line> = parts.iter().filter_map(|p| if let Part::Line(l) = p { Some(l) } else { None }).collect();
        let pitch = |size: f32| line_pitch(&lines, size);
        let width = lines.iter().map(|l| l.rect.w()).fold(0.0, f32::max);
        let list_left = lines.iter().filter_map(|l| l.marker.as_ref()).map(|m| m.1).fold(f32::MAX, f32::min);
        // Imágenes que salen en medio de un párrafo: detrás de él.
        let mut waiting: Vec<Rect> = Vec::new();
        let mut cur: Vec<&Line> = Vec::new();
        let mut k = 0usize;
        for p in &parts {
            match p {
                Part::Picture(r) => waiting.push(*r),
                Part::Line(line) => {
                    if let Some(prev) = cur.last().copied() {
                        let between = waiting.iter().any(|r| r.t < line.rect.t && r.b > prev.rect.b - 2.0 && r.l < line.rect.r && r.r > line.rect.l);
                        let near = &lines[k.saturating_sub(4)..(k + 4).min(lines.len())];
                        let ends = if between { !continues(&cur, line) } else { self.breaks(&cur, line, lines.get(k + 1).copied(), near, (pitch(line.size), width)) };
                        if ends {
                            self.push(&cur, list_left, out);
                            cur.clear();
                        }
                    }
                    if cur.is_empty() {
                        out.extend(waiting.drain(..).map(Block::image));
                    }
                    cur.push(line);
                    k += 1;
                }
            }
        }
        self.push(&cur, list_left, out);
        out.extend(waiting.into_iter().map(Block::image));
    }

    /// ¿Empieza un bloque nuevo en `line`, detrás de las líneas de `cur`?
    fn breaks(&self, cur: &[&Line], line: &Line, next: Option<&Line>, near: &[&Line], (pitch, width): (f32, f32)) -> bool {
        let prev = cur[cur.len() - 1];
        let em = line.size.max(prev.size);
        let code = |l: &Line| !self.style.mono && l.share(|w| w.mono) > 0.9;
        let step = line.base - prev.base;
        if code(prev) || code(line) {
            return code(prev) != code(line) || step > 2.2 * pitch;
        }
        if prev.alone || line.alone {
            return true;
        }
        let mono = |l: &Line| l.share(|w| w.mono) > 0.5;
        if (line.size - prev.size).abs() > if mono(line) != mono(prev) { 0.25 } else { 0.08 } * em {
            return true;
        }
        if step > 1.22 * pitch || step < 0.0 {
            return true;
        }
        let sentence_end = ends_sentence(&prev.text());
        if let Some((m, l)) = &line.marker {
            let bullet = m.chars().count() == 1;
            let listed = cur[0].marker.is_some() || sentence_end || prev.text().trim_end().ends_with(':') || (l - prev.left()).abs() > 0.8 * em;
            if bullet || listed {
                return true;
            }
        }
        // Una lista de términos: cada entrada empieza con el suyo en negrita
        // (o en ancho fijo), en el margen.
        let term = |l: &Line| l.words.first().is_some_and(|w| w.bold || w.mono) && l.share(|w| w.bold || w.mono) < 0.9;
        if term(cur[0]) && term(line) && (line.left() - cur[0].left()).abs() < 0.3 * em {
            return true;
        }
        if prev.text().ends_with(':') && line.text().starts_with(|c: char| !c.is_alphanumeric()) {
            return true;
        }
        // Todo en negrita y luego no (un título pegado a su texto).
        let right = near.iter().filter(|l| (l.size - line.size).abs() < 0.08 * em).map(|l| l.rect.r).fold(prev.rect.r, f32::max);
        if prev.bold() != line.bold() && right - prev.rect.r > 1.5 * em {
            return true;
        }
        let centered = (prev.center() - line.center()).abs() < 0.8 * em && (prev.rect.l - line.rect.l).abs() > 0.8 * em;
        let first = line.words.first().map_or(0.0, |w| w.r - w.l);
        if centered {
            // Un título en varias líneas; o líneas sueltas (una dirección),
            // si a la anterior le sobraba más de la mitad.
            return prev.rect.w() + first + em < 0.5 * width;
        }
        // La primera palabra habría cabido en la línea anterior.
        let lower = line.text().chars().next().is_some_and(char::is_lowercase);
        if right - prev.rect.r > first + 1.2 * em && (sentence_end || !lower) {
            return true;
        }
        // Sangrías.
        let step_in = line.left() - prev.text_left();
        if step_in > 0.8 * em && line.marker.is_none() {
            // Más adentro: la primera línea de otro párrafo, si la siguiente
            // vuelve; si no, es la sangría francesa de este.
            let returns = next.is_none_or(|n| n.left() < line.left() - 0.8 * em);
            return cur.len() > 1 && returns || cur.len() == 1 && returns && sentence_end;
        }
        if step_in < -0.8 * em && cur.len() > 1 {
            // Vuelve al margen después de ir metido: otra entrada.
            return true;
        }
        false
    }

    fn push(&self, cur: &[&Line], list_left: f32, out: &mut Vec<Block>) {
        let Some(first) = cur.first() else { return };
        let body = self.style.size;
        let rect = cur.iter().map(|l| l.rect).reduce(|a, b| a.union(&b)).expect("hay líneas");
        if !self.style.mono && cur.iter().all(|l| l.share(|w| w.mono) > 0.9) && (cur.len() > 1 || first.chars() > 12) {
            return out.push(self.code(cur, rect));
        }
        let mut spans = Vec::new();
        for l in cur {
            self.append(l, &mut spans);
        }
        let mut b = Block { kind: BlockKind::Paragraph, spans, marker: String::new(), indent: 0, small: cur.iter().map(|l| l.size).fold(0.0, f32::max) < 0.88 * body, rect };
        let text = b.text();
        let n = text.chars().count();
        if n == 0 {
            return;
        }
        let ratio = first.size / body;
        let letters = text.chars().filter(|c| c.is_alphabetic()).count();
        let shout = letters >= 4 && text.chars().filter(|c| c.is_alphabetic()).all(char::is_uppercase);
        let plain_code = first.share(|w| w.mono) > 0.9 || text.contains(['=', '_']);
        let closed = text.trim_end().ends_with(['.', ',', ';', ':']);
        let bullet = first.marker.as_ref().is_some_and(|(m, _)| !m.contains(char::is_alphanumeric));
        let level = if letters == 0 || n > 240 || bullet {
            None
        } else if ratio >= 1.7 {
            Some(1)
        } else if ratio >= 1.35 {
            Some(2)
        } else if (ratio >= 1.12 && n <= 160 && cur.len() <= 3) || (ratio > 0.94 && cur.len() <= 2 && n <= 120 && !closed && !plain_code && (shout && n <= 70 || cur.iter().all(|l| l.bold()))) {
            Some(3)
        } else {
            None
        };
        if let Some(level) = level {
            b.kind = BlockKind::Heading(level);
            // «1. Introducción»: el número es parte del título.
            if let Some((m, _)) = &first.marker {
                b.spans.insert(0, Span { text: format!("{m} "), bold: false, italic: false, superscript: false, link: None });
            }
            // En un título todo va igual.
            for s in &mut b.spans {
                s.bold = false;
            }
            merge_spans(&mut b.spans);
        } else if let Some((m, l)) = &first.marker {
            b.kind = BlockKind::ListItem;
            b.marker = m.clone();
            // Una lista dentro de otra.
            b.indent = ((l - list_left) / (1.4 * body)).round().clamp(0.0, 3.0) as u8;
            b.rect.l = *l;
        }
        out.push(b);
    }

    fn code(&self, cur: &[&Line], rect: Rect) -> Block {
        let size = cur[0].size;
        let mut text = String::new();
        for (i, l) in cur.iter().enumerate() {
            if i > 0 {
                text.push('\n');
            }
            // Cada letra ocupa lo mismo: los huecos se cuentan en letras.
            let mut x = rect.l;
            for w in &l.words {
                let cols = ((w.l - x) / (0.6 * size)).round().max(if x > rect.l && !w.glue { 1.0 } else { 0.0 });
                text.extend(std::iter::repeat_n(' ', cols.min(60.0) as usize));
                text.push_str(&w.text);
                x = w.r;
            }
        }
        let span = Span { text, bold: false, italic: false, superscript: false, link: None };
        Block { kind: BlockKind::Code, spans: vec![span], marker: String::new(), indent: 0, small: false, rect }
    }

    /// Añade una línea a las anteriores, con el espacio (o el guion de
    /// partir la palabra) que toque.
    fn append(&self, line: &Line, spans: &mut Vec<Span>) {
        for (i, w) in line.words.iter().enumerate() {
            let sep = if spans.is_empty() || (i > 0 && w.glue) {
                ""
            } else if i > 0 {
                " "
            } else {
                line_joint(spans, &w.text)
            };
            let superscript = w.size < 0.8 * line.size && w.base < line.base - 0.12 * line.size;
            let link = w.link.and_then(|k| self.page.links.get(k)).cloned();
            match spans.last_mut() {
                Some(s) if s.bold == w.bold && s.italic == w.italic && s.superscript == superscript && s.link == link => {
                    s.text.push_str(sep);
                    s.text.push_str(&w.text);
                }
                Some(s) => {
                    s.text.push_str(sep);
                    spans.push(Span { text: w.text.clone(), bold: w.bold, italic: w.italic, superscript, link });
                }
                None => spans.push(Span { text: w.text.clone(), bold: w.bold, italic: w.italic, superscript, link }),
            }
        }
    }
}

/// Junta los trozos seguidos con el mismo estilo.
fn merge_spans(spans: &mut Vec<Span>) {
    let mut out: Vec<Span> = Vec::with_capacity(spans.len());
    for s in spans.drain(..) {
        match out.last_mut() {
            Some(p) if p.bold == s.bold && p.italic == s.italic && p.superscript == s.superscript && p.link == s.link => p.text.push_str(&s.text),
            _ => out.push(s),
        }
    }
    *spans = out;
}

/// Lo que va entre el final de una línea y la primera palabra de la
/// siguiente. Quita el guion si solo partía la palabra.
fn line_joint(spans: &mut [Span], next: &str) -> &'static str {
    let Some(last) = spans.last_mut() else { return "" };
    let n = next.chars().next().unwrap_or(' ');
    let mut back = last.text.chars().rev();
    let (end, before) = (back.next().unwrap_or(' '), back.next().unwrap_or(' '));
    if end == '\u{AD}' || (matches!(end, '-' | '‐') && before.is_alphabetic() && n.is_lowercase()) {
        last.text.pop();
        return "";
    }
    if matches!(end, '-' | '‐' | '/') && before.is_alphanumeric() || (is_cjk(end) && is_cjk(n)) {
        return "";
    }
    " "
}

fn is_cjk(c: char) -> bool {
    matches!(c, '\u{3000}'..='\u{30FF}' | '\u{3400}'..='\u{9FFF}' | '\u{AC00}'..='\u{D7AF}' | '\u{F900}'..='\u{FAFF}' | '\u{FF00}'..='\u{FF60}')
}

fn ends_sentence(t: &str) -> bool {
    t.trim_end().trim_end_matches(['"', '”', '»', '’', ')', ']']).ends_with(['.', '?', '!', ':', ';', '…', '。'])
}

/// La frase sigue: la anterior no acabó y esta empieza en minúscula.
fn continues(cur: &[&Line], line: &Line) -> bool {
    let prev = cur[cur.len() - 1];
    line.marker.is_none() && (line.size - prev.size).abs() < 0.08 * prev.size && !ends_sentence(&prev.text()) && line.text().chars().next().is_some_and(char::is_lowercase)
}

/// Distancia normal entre líneas de este tamaño.
fn line_pitch(lines: &[&Line], size: f32) -> f32 {
    let same = |l: &Line| (l.size - size).abs() < 0.06 * size;
    let mut d: Vec<f32> = lines.windows(2).filter(|w| same(w[0]) && same(w[1])).map(|w| w[1].base - w[0].base).filter(|d| *d > 0.7 * size && *d < 3.0 * size).collect();
    if d.is_empty() {
        return 1.3 * size;
    }
    d.sort_by(f32::total_cmp);
    // Con pocas líneas, la mitad puede ser separación entre párrafos.
    if d.len() < 5 { d[0].min(1.5 * size) } else { d[d.len() / 3] }
}

/// Quita los números de línea de un listado de código: con ellos parecería
/// una tabla, y al leer sobran.
fn drop_line_numbers(rows: &mut Vec<Row>) {
    let number = |p: &Item| p.words.len() == 1 && p.words[0].text.len() <= 4 && p.words[0].text.bytes().all(|b| b.is_ascii_digit());
    let mono = |p: &Item| p.words.iter().all(|w| w.mono);
    let numbered: Vec<f32> = rows.iter().filter(|r| r.parts.len() > 1 && number(&r.parts[0]) && r.parts[1..].iter().all(mono)).map(|r| r.parts[0].rect.r).collect();
    if numbered.len() < 3 {
        return;
    }
    let (min, max) = (numbered.iter().copied().fold(f32::MAX, f32::min), numbered.iter().copied().fold(f32::MIN, f32::max));
    for r in rows.iter_mut() {
        if number(&r.parts[0]) && (min - 2.0..=max + 2.0).contains(&r.parts[0].rect.r) && r.parts[1..].iter().all(mono) {
            r.parts.remove(0);
            if let Some(rect) = r.parts.iter().map(|p| p.rect).reduce(|a, b| a.union(&b)) {
                (r.rect, r.base, r.size) = (rect, r.parts[0].base, r.parts[0].size);
            }
        }
    }
    rows.retain(|r| !r.parts.is_empty());
}

/// Qué filas son de una fórmula puesta en su propia línea. No se puede
/// recolocar (las fracciones, los límites… son posiciones): irá como imagen.
fn formula_rows(rows: &[Row], body: f32) -> Vec<bool> {
    let words = |r: &Row| r.parts.iter().flat_map(|p| p.words.clone()).collect::<Vec<Word>>();
    // Palabras de verdad, no variables ni funciones.
    let real = |ws: &[Word]| -> usize {
        ws.iter()
            .flat_map(|w| w.text.split(|c: char| !c.is_alphabetic()))
            .filter(|t| t.chars().count() >= 3 && !matches!(*t, "sin" | "cos" | "tan" | "log" | "exp" | "max" | "min" | "lim" | "arg" | "det" | "mod" | "sup" | "inf" | "sen"))
            .map(|t| t.chars().count())
            .sum()
    };
    let sign = |c: char| matches!(c, '=' | '<' | '>' | '≤' | '≥' | '≠' | '≈' | '≃' | '≡' | '∝' | '∈' | '→' | '⇒' | '↔' | '∑' | '∏' | '∫' | '√' | '∂' | '∇' | '±' | '×' | '÷');
    let mut is: Vec<bool> = rows
        .iter()
        .map(|r| {
            let ws = words(r);
            let n: usize = ws.iter().map(|w| w.text.chars().count()).sum();
            let math: usize = ws.iter().filter(|w| w.math).map(|w| w.text.chars().count()).sum();
            let signs = ws.iter().any(|w| !w.mono && w.text.chars().any(sign));
            let styled = ws.iter().any(|w| w.math || (w.italic && w.text.chars().count() <= 2));
            (3..100).contains(&n) && signs && styled && real(&ws) * 5 <= n || (math >= 2 && math * 5 >= n * 2 && n < 100)
        })
        .collect();
    // Las filas pegadas sin palabras: numeradores, límites, corchetes…
    let near = |a: usize, b: usize| rows[b].rect.t - rows[a].rect.b < 0.7 * body;
    let loose = |k: usize| {
        let ws = words(&rows[k]);
        real(&ws) == 0 && ws.iter().map(|w| w.text.chars().count()).sum::<usize>() <= 40
    };
    for k in 1..rows.len() {
        is[k] |= is[k - 1] && near(k - 1, k) && loose(k);
    }
    for k in (0..rows.len().saturating_sub(1)).rev() {
        is[k] |= is[k + 1] && near(k, k + 1) && loose(k);
    }
    is
}

/// «Título      12»: una línea de un índice sin puntos.
fn is_toc_row(r: &Row) -> bool {
    let Some(last) = r.parts.last().and_then(|p| p.words.last()) else { return false };
    let title: usize = r.parts.iter().map(Item::chars).sum::<usize>() - last.text.chars().count();
    let letters = r.parts[0].words.iter().chain(r.parts.get(1).iter().flat_map(|p| &p.words)).any(|w| w.text.chars().filter(|c| c.is_alphabetic()).count() >= 3);
    r.parts.len() >= 2 && r.parts.len() <= 3 && r.parts[r.parts.len() - 1].words.len() <= 2 && title >= 3 && letters && last.text.len() <= 4 && last.text.bytes().all(|b| b.is_ascii_digit() || b"ivxlc".contains(&b))
}

/// Una línea de un índice, con puntos o sin ellos.
fn in_toc(r: &Row) -> bool {
    is_toc_row(r) || {
        let t: String = r.parts.iter().map(Item::text).collect();
        t.contains(". . . .") || t.contains(".....")
    }
}

/// Cuántas de las primeras filas forman una tabla sin bordes: varias filas
/// seguidas con celdas y un hueco vertical en común.
fn table_at(rows: &[Row]) -> Option<usize> {
    let code = |r: &Row| r.parts.iter().flat_map(|p| &p.words).all(|w| w.mono);
    if rows[0].parts.len() < 2 || code(&rows[0]) {
        return None;
    }
    let mut end = 1;
    let mut multi = 1;
    let mut k = 1;
    while k < rows.len() {
        let gap = rows[k].base - rows[k - 1].base;
        if gap > 3.2 * rows[k].size.max(rows[k - 1].size) {
            break;
        }
        if rows[k].parts.len() >= 2 {
            multi += 1;
            end = k + 1;
        } else if k + 1 - end > 2 {
            break;
        }
        k += 1;
    }
    if multi < 3 {
        return None;
    }
    // Un índice no es una tabla.
    if rows[..end].iter().filter(|r| in_toc(r)).count() * 10 > end * 7 {
        return None;
    }
    // Las líneas justificadas también tienen huecos, pero cada una en un sitio.
    let l = rows[..end].iter().map(|r| r.rect.l).fold(f32::MAX, f32::min);
    let r = rows[..end].iter().map(|r| r.rect.r).fold(f32::MIN, f32::max);
    let clear = |x: f32| {
        let w = 0.3 * rows[0].size;
        rows[..end].iter().filter(|r| r.parts.len() >= 2).all(|r| r.parts.iter().all(|p| p.rect.r <= x - w || p.rect.l >= x + w))
    };
    let mut x = l + 4.0;
    while x < r - 4.0 {
        if clear(x) && rows[..end].iter().filter(|r| r.rect.l < x && r.rect.r > x).count() >= 3 {
            return Some(end);
        }
        x += 2.0;
    }
    None
}

/// Une un párrafo que sigue en la columna de al lado.
fn join_split(blocks: &mut Vec<Block>, style: &BodyStyle) {
    let mut i = 0;
    while i < blocks.len() {
        // El siguiente texto normal, saltando imágenes, notas y pies.
        let next = (i + 1..blocks.len().min(i + 5)).find(|&j| blocks[j].kind != BlockKind::Image && !blocks[j].small);
        match next {
            Some(j) if may_join(&blocks[i], &blocks[j], style) => {
                let b = blocks.remove(j);
                join(&mut blocks[i], b);
            }
            _ => i += 1,
        }
    }
}

/// `b` es la continuación de `a`: la frase no acabó y sigue en minúscula.
fn may_join(a: &Block, b: &Block, _style: &BodyStyle) -> bool {
    matches!(a.kind, BlockKind::Paragraph | BlockKind::ListItem)
        && b.kind == BlockKind::Paragraph
        && a.small == b.small
        && {
            let (ta, tb) = (a.text(), b.text());
            ta.chars().count() > 40 && !ends_sentence(&ta) && !is_caption(&ta) && tb.chars().next().is_some_and(char::is_lowercase)
        }
}

fn join(a: &mut Block, b: Block) {
    let first = b.spans.first().map(|s| s.text.clone()).unwrap_or_default();
    let sep = line_joint(&mut a.spans, &first);
    if let Some(s) = a.spans.last_mut() {
        s.text.push_str(sep);
    }
    a.spans.extend(b.spans);
    merge_spans(&mut a.spans);
}

/// Une el último párrafo de una página con el primero de la siguiente, si
/// es el mismo. Devuelve lo que sobra de la siguiente.
pub fn join_pages(page: &mut [Block], next: &[Block], style: &BodyStyle) -> bool {
    let Some(first) = next.iter().find(|b| b.kind != BlockKind::Image && !b.small) else { return false };
    let Some(last) = page.iter_mut().rev().find(|b| b.kind != BlockKind::Image && !b.small) else { return false };
    if !may_join(last, first, style) {
        return false;
    }
    join(last, first.clone());
    true
}

/// Quita el párrafo que ya se unió a la página anterior.
pub fn drop_joined(blocks: &mut Vec<Block>) {
    if let Some(i) = blocks.iter().position(|b| b.kind != BlockKind::Image && !b.small) {
        blocks.remove(i);
    }
}

/// ¿Está en un alfabeto que se lee de derecha a izquierda? Aquí las palabras
/// se ordenan de izquierda a derecha: saldría al revés.
pub fn right_to_left(blocks: &[Block]) -> bool {
    let (mut rtl, mut all) = (0, 0);
    for c in blocks.iter().flat_map(|b| &b.spans).flat_map(|s| s.text.chars()).filter(|c| c.is_alphabetic()) {
        all += 1;
        rtl += matches!(c, '\u{0590}'..='\u{08FF}' | '\u{FB1D}'..='\u{FDFF}' | '\u{FE70}'..='\u{FEFF}') as usize;
    }
    rtl * 4 > all
}

/// Letras de texto corrido (párrafos de verdad, no rótulos ni celdas).
pub fn prose_chars(blocks: &[Block]) -> usize {
    blocks
        .iter()
        .filter(|b| matches!(b.kind, BlockKind::Paragraph | BlockKind::ListItem | BlockKind::Code))
        .map(|b| b.text().chars().count())
        .filter(|&n| n >= 60)
        .sum()
}

#[cfg(test)]
mod tests {
    use super::*;

    const BODY: BodyStyle = BodyStyle { size: 10.0, mono: false };

    /// Escribe `text` en una línea que empieza en `x`, con letras de ancho
    /// fijo (media letra) y la base en `y`.
    fn write(out: &mut Vec<Word>, x: f32, y: f32, size: f32, text: &str) {
        let mut l = x;
        for t in text.split(' ') {
            let r = l + t.chars().count() as f32 * size * 0.5;
            // (Un espacio al principio: solo sangra.)
            if t.is_empty() {
                l += size * 0.3;
                continue;
            }
            out.push(Word { text: t.into(), l, r, t: y - 0.7 * size, b: y + 0.2 * size, base: y, size, ..Word::default() });
            l = r + size * 0.3;
        }
    }

    fn page(words: Vec<Word>) -> PageInput {
        PageInput { width: 600.0, height: 800.0, words, ..PageInput::default() }
    }

    fn blocks(p: PageInput) -> Vec<Block> {
        PageParts::new(p).blocks(&[], &BODY)
    }

    /// Líneas de una columna, una debajo de otra.
    fn column(out: &mut Vec<Word>, x: f32, y: f32, lines: &[&str]) {
        for (i, l) in lines.iter().enumerate() {
            write(out, x, y + 12.0 * i as f32, 10.0, l);
        }
    }

    #[test]
    fn une_las_lineas_y_separa_los_parrafos() {
        let mut w = Vec::new();
        column(&mut w, 60.0, 200.0, &["Un texto largo que ocupa varias lí-", "neas de la página y sigue hasta el", "final del párrafo."]);
        column(&mut w, 60.0, 254.0, &["Otro párrafo, separado del anterior", "por un hueco más grande."]);
        let b = blocks(page(w));
        assert_eq!(b.iter().map(Block::text).collect::<Vec<_>>(), ["Un texto largo que ocupa varias líneas de la página y sigue hasta el final del párrafo.", "Otro párrafo, separado del anterior por un hueco más grande."]);
    }

    #[test]
    fn parrafos_con_sangria_y_sin_hueco() {
        let mut w = Vec::new();
        column(&mut w, 60.0, 200.0, &["Primera frase de un párrafo normal", "que sigue en esta línea y se acaba."]);
        write(&mut w, 75.0, 224.0, 10.0, "El segundo empieza más adentro y");
        column(&mut w, 60.0, 236.0, &["vuelve al margen en la siguiente lí-", "nea."]);
        let b = blocks(page(w));
        assert_eq!(b.len(), 2, "{b:#?}");
        assert!(b[1].text().ends_with("en la siguiente línea."));
    }

    #[test]
    fn lee_las_columnas_en_orden() {
        let mut w = Vec::new();
        write(&mut w, 120.0, 150.0, 20.0, "Título que cruza las columnas");
        let left = ["La primera columna se lee entera de", "arriba abajo antes de pasar a la que", "tiene al lado, aunque sus líneas es-", "tén a la misma altura, porque así es", "como se lee un artículo impreso que"];
        let right = ["continúa en la segunda columna sin", "que se note dónde se partió la frase", "ni se mezclen palabras de las dos. Y", "termina con unas cuantas líneas más", "de relleno para que haya bastantes."];
        column(&mut w, 60.0, 200.0, &left);
        column(&mut w, 320.0, 200.0, &right);
        let b = blocks(page(w));
        assert_eq!(b[0].kind, BlockKind::Heading(1));
        assert_eq!(b.len(), 2, "{b:#?}");
        assert!(b[1].text().contains("sus líneas estén a la misma altura") && b[1].text().contains("artículo impreso que continúa en la segunda"), "{}", b[1].text());
    }

    #[test]
    fn listas_y_titulos() {
        let mut w = Vec::new();
        write(&mut w, 60.0, 180.0, 14.0, "Qué hace falta");
        column(&mut w, 60.0, 210.0, &["• El primer elemento de la lista, que", "  ocupa dos líneas."]);
        column(&mut w, 60.0, 234.0, &["• El segundo.", "1. Uno numerado."]);
        let b = blocks(page(w));
        assert_eq!(b[0].kind, BlockKind::Heading(2));
        let items: Vec<(&str, String)> = b[1..].iter().map(|b| (b.marker.as_str(), b.text())).collect();
        assert_eq!(items, [("•", "El primer elemento de la lista, que ocupa dos líneas.".to_string()), ("•", "El segundo.".to_string()), ("1.", "Uno numerado.".to_string())]);
    }

    #[test]
    fn quita_cabeceras_repetidas_y_numeros_de_pagina() {
        let make = |n: usize| {
            let mut w = Vec::new();
            write(&mut w, 60.0, 40.0, 9.0, &format!("Manual de uso {n}"));
            column(&mut w, 60.0, 200.0, &["El texto de la página, que no se re-", "pite en las demás."]);
            write(&mut w, 300.0, 770.0, 9.0, &n.to_string());
            PageParts::new(page(w))
        };
        let (a, b) = (make(4), make(5));
        let out = b.blocks(&[&a], &BODY);
        assert_eq!(out.iter().map(Block::text).collect::<Vec<_>>(), ["El texto de la página, que no se repite en las demás."]);
        // Sola, la cabecera se queda: no se sabe que lo es.
        assert_eq!(b.blocks(&[], &BODY).len(), 2);
    }

    #[test]
    fn figuras_y_tablas_como_imagen() {
        let mut w = Vec::new();
        column(&mut w, 60.0, 200.0, &["Antes de la figura hay un párrafo.", "Con dos líneas."]);
        write(&mut w, 200.0, 300.0, 8.0, "Eje");
        write(&mut w, 60.0, 400.0, 10.0, "Figura 1: un gráfico.");
        for (i, r) in ["Ana 12 Sí", "Luis 7 No", "Eva 31 Sí", "Juan 4 No"].iter().enumerate() {
            for (k, t) in r.split(' ').enumerate() {
                write(&mut w, 60.0 + 120.0 * k as f32, 460.0 + 14.0 * i as f32, 10.0, t);
            }
        }
        let mut p = page(w);
        // Un gráfico: muchos trazos.
        p.graphics = (0..20).map(|i| Graphic { rect: Rect::new(150.0 + 8.0 * i as f32, 260.0, 155.0 + 8.0 * i as f32, 360.0), image: false }).collect();
        let b = blocks(p);
        let kinds: Vec<BlockKind> = b.iter().map(|b| b.kind).collect();
        assert_eq!(kinds.iter().filter(|k| **k == BlockKind::Image).count(), 2, "{b:#?}");
        assert!(b.iter().all(|b| !b.text().contains("Eje") && !b.text().contains("Luis")));
        let fig = b.iter().position(|b| b.kind == BlockKind::Image).unwrap();
        assert!(b[fig + 1].text().starts_with("Figura 1"));
    }

    #[test]
    fn un_recuadro_con_texto_no_es_una_figura() {
        let mut w = Vec::new();
        column(&mut w, 70.0, 200.0, &["Un aviso dentro de un recuadro de co-", "lor, con su texto seguido."]);
        let mut p = page(w);
        p.graphics = vec![Graphic { rect: Rect::new(60.0, 180.0, 280.0, 230.0), image: false }];
        assert_eq!(blocks(p)[0].text(), "Un aviso dentro de un recuadro de color, con su texto seguido.");
    }

    #[test]
    fn une_un_parrafo_partido_entre_paginas() {
        let para = |t: &str| Block { kind: BlockKind::Paragraph, spans: vec![Span { text: t.into(), bold: false, italic: false, superscript: false, link: None }], marker: String::new(), indent: 0, small: false, rect: Rect::new(0.0, 0.0, 1.0, 1.0) };
        let mut a = vec![para("Una frase bastante larga que no cabe en la pá-")];
        let mut b = vec![para("gina y sigue en la siguiente."), para("Otra cosa.")];
        assert!(join_pages(&mut a, &b, &BODY));
        drop_joined(&mut b);
        assert_eq!(a[0].text(), "Una frase bastante larga que no cabe en la página y sigue en la siguiente.");
        assert_eq!(b.len(), 1);
        // Acabada en punto: no se une.
        assert!(!join_pages(&mut [para("Una frase bastante larga que sí se acaba aquí.")], &[para("y otra")], &BODY));
    }

    #[test]
    fn indices_y_letras_separadas() {
        let mut w = Vec::new();
        column(&mut w, 60.0, 200.0, &["1.1 Primer apartado . . . . . . . . . . . . . 5", "1.2 Segundo apartado . . . . . . . . . . . . 12"]);
        let b = blocks(page(w));
        assert_eq!(b.iter().map(Block::text).collect::<Vec<_>>(), ["1.1 Primer apartado … 5", "1.2 Segundo apartado … 12"]);
        // Letra a letra, con las palabras algo más lejos.
        let mut w = Vec::new();
        let mut x = 60.0;
        for t in ["TÍTULO", "ESPACIADO"] {
            for c in t.chars() {
                write(&mut w, x, 200.0, 10.0, &c.to_string());
                x += 7.0;
            }
            x += 6.0;
        }
        assert_eq!(blocks(page(w))[0].text(), "TÍTULO ESPACIADO");
    }

    #[test]
    fn numeros_de_pagina() {
        for t in ["12", "- 12 -", "Página 3 de 10", "iv", "3/10", "Page 7"] {
            assert!(is_page_number(t), "{t}");
        }
        for t in ["2015 fue un buen año", "Capítulo", "Anexo 3"] {
            assert!(!is_page_number(t), "{t}");
        }
    }
}
