//! Muestra un PDF como lo ve el modo lectura.
//!
//!   cargo run -p form-pdf-reader-core --example lectura -- fichero.pdf [página inicial] [página final]

use form_pdf_reader::pdfium::Document;
use form_pdf_reader::reflow::BlockKind;
use std::path::Path;
use std::time::Instant;

fn main() -> anyhow::Result<()> {
    let a: Vec<String> = std::env::args().collect();
    form_pdf_reader::pdfium::init();
    let doc = Document::open(Path::new(&a[1]))?;
    let n = doc.page_count();
    let t = Instant::now();
    println!("{n} páginas; modo lectura: {} ({:?})", doc.reading_mode_available(), t.elapsed());
    let from = a.get(2).and_then(|s| s.parse::<usize>().ok()).unwrap_or(1).max(1);
    let to = a.get(3).and_then(|s| s.parse::<usize>().ok()).unwrap_or(from + 2).min(n);
    let t = Instant::now();
    for p in from..=to {
        println!("\n======== página {p}");
        for b in doc.reflow_page(p - 1) {
            let small = if b.small { " pequeño" } else { "" };
            match b.kind {
                BlockKind::Heading(l) => println!("[T{l}] {}", b.text()),
                BlockKind::Paragraph => println!("[P{small}] {}", b.text()),
                BlockKind::ListItem => println!("[L{}{small}] {} | {}", b.indent, b.marker, b.text()),
                BlockKind::Code => println!("[C]\n{}", b.text()),
                BlockKind::Image => println!("[IMAGEN {:.0},{:.0} {:.0}x{:.0}]", b.rect.l, b.rect.t, b.rect.w(), b.rect.h()),
            }
        }
    }
    eprintln!("{} páginas en {:?}", to + 1 - from, t.elapsed());
    Ok(())
}
