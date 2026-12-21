//! Modo lectura con PDF de verdad. En su propio fichero (su propio proceso):
//! PDFium solo se puede usar desde un hilo.

use form_pdf_reader::pdfium::{Document, Link};
use form_pdf_reader::reflow::{Block, BlockKind};
use std::path::Path;

/// El modo lectura: un documento a dos columnas sale en orden, con los
/// párrafos y las palabras partidas unidos, también entre páginas, y sin
/// cabeceras ni números de página. No se ofrece en los formularios.
#[test]
fn modo_lectura() {
    let doc = Document::open(Path::new("tests/fixtures/lectura.pdf")).unwrap();
    assert!(doc.reading_mode_available());
    let pages: Vec<Vec<Block>> = (0..doc.page_count()).map(|p| doc.reflow_page(p)).collect();
    let all: Vec<&Block> = pages.iter().flatten().collect();
    let titles: Vec<String> = all.iter().filter(|b| matches!(b.kind, BlockKind::Heading(_))).map(|b| b.text()).collect();
    assert_eq!(titles.len(), 16, "{titles:#?}");
    // El número de cada apartado, en orden.
    for (i, t) in titles[1..].iter().enumerate() {
        assert!(t.starts_with(&format!("{}. ", i + 1)), "{t}");
    }
    // Hay cinco párrafos distintos, que se repiten enteros.
    let mut paras: Vec<String> = all.iter().filter(|b| b.kind == BlockKind::Paragraph && b.text().len() > 60).map(|b| b.text()).collect();
    assert_eq!(paras.len(), 45);
    paras.sort();
    paras.dedup();
    assert_eq!(paras.len(), 5, "{paras:#?}");
    let list: Vec<&&Block> = all.iter().filter(|b| b.kind == BlockKind::ListItem).collect();
    assert_eq!(list.len(), 9);
    assert!(list.iter().all(|b| b.marker == "•"));
    let text: String = all.iter().map(|b| b.text() + "\n").collect();
    assert!(!text.contains("Documento de prueba") && !text.contains("- 2 -"), "cabeceras o números de página");
    // Donde se dice que está cada bloque hay algo dibujado.
    let r = pages[0][0].rect;
    let (w, h) = doc.page_size(0);
    let px = doc.render_region(0, w as i32, h as i32, r.l as i32, r.t as i32, r.w() as i32, r.h() as i32).unwrap();
    assert!(px.chunks(4).filter(|c| c[0] < 128).count() > 100);
    // Los enlaces siguen siéndolo.
    let doc = Document::open(Path::new("tests/fixtures/enlaces.pdf")).unwrap();
    let blocks = doc.reflow_page(0);
    assert!(blocks.iter().flat_map(|b| &b.spans).any(|s| s.link == Some(Link::Uri("https://example.com/enlace".into()))), "{blocks:#?}");
    // Formularios (dinámicos o llenos de campos) y poco texto: no.
    for f in ["TINTERNET_original.pdf", "acroform.pdf", "enlaces.pdf", "corpus/gencat-22100.pdf", "corpus/irs-f1040x.pdf", "corpus/uscis-i9.pdf"] {
        assert!(!Document::open(&Path::new("tests/fixtures").join(f)).unwrap().reading_mode_available(), "{f}");
    }
}
