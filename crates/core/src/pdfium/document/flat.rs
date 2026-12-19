//! Páginas con muchísimas anotaciones, como las notas a mano de los
//! cuadernos BOOX, que guardan cada trazo como un sello. PDFium vuelve a
//! leer todas las anotaciones de la página en cada `FPDF_RenderPageBitmap`
//! con `FPDF_ANNOT`: con miles, cada trozo de página tarda medio segundo y
//! la interfaz se atasca al desplazarse. Esas páginas se dibujan desde una
//! copia del documento, solo en memoria, con las anotaciones aplanadas en el
//! contenido: PDFium las lee una vez y cada trozo sale de 5 a 8 veces más
//! rápido. La copia se rehace cuando cambian las anotaciones.

use super::{Document, sys};
use std::collections::{HashMap, HashSet};
use std::ffi::{c_int, c_void};

unsafe extern "C" {
    // fpdf_flatten.h (no está en sys.rs).
    fn FPDFPage_Flatten(page: sys::FPDF_PAGE, flag: c_int) -> c_int;
}

/// A partir de cuántas anotaciones una página se dibuja aplanada.
const HEAVY_ANNOTS: c_int = 300;
/// `FLAT_NORMALDISPLAY`: las anotaciones que se ven en pantalla.
const FLAT_NORMAL_DISPLAY: c_int = 0;

#[derive(Default)]
pub(super) struct FlatCache {
    /// Por página: si se dibuja aplanada.
    heavy: HashMap<usize, bool>,
    copy: Option<FlatCopy>,
    /// No se pudo hacer la copia: se dibuja como siempre.
    failed: bool,
    /// Páginas con anotaciones nuevas o cambiadas desde la última copia.
    changed: HashSet<usize>,
}

/// El documento abierto otra vez solo para dibujar, con las páginas pesadas
/// ya aplanadas.
struct FlatCopy {
    doc: sys::FPDF_DOCUMENT,
    pages: HashMap<usize, sys::FPDF_PAGE>,
    /// PDFium lee los bytes de forma perezosa: viven tanto como `doc`.
    _bytes: Box<[u8]>,
}

impl Drop for FlatCopy {
    fn drop(&mut self) {
        unsafe {
            for p in self.pages.values().filter(|p| !p.is_null()) {
                sys::FPDF_ClosePage(*p);
            }
            sys::FPDF_CloseDocument(self.doc);
        }
    }
}

impl FlatCopy {
    /// La página `idx` aplanada (se carga y aplana la primera vez).
    fn page(&mut self, idx: usize) -> sys::FPDF_PAGE {
        *self.pages.entry(idx).or_insert_with(|| unsafe {
            let p = sys::FPDF_LoadPage(self.doc, idx as c_int);
            if p.is_null() || FPDFPage_Flatten(p, FLAT_NORMAL_DISPLAY) == 0 {
                if !p.is_null() {
                    sys::FPDF_ClosePage(p);
                }
                return std::ptr::null_mut();
            }
            // Lo aplanado se lee al volver a cargar la página.
            sys::FPDF_ClosePage(p);
            sys::FPDF_LoadPage(self.doc, idx as c_int)
        })
    }
}

impl Document {
    /// La página `idx` aplanada para dibujarla, si es de las que tienen
    /// muchísimas anotaciones (y ningún campo de formulario, que tiene que
    /// seguir vivo).
    pub(super) fn flat_page(&self, idx: usize) -> Option<sys::FPDF_PAGE> {
        if self.xfa_loaded || !self.flat_enabled {
            return None;
        }
        let mut cache = self.flat.borrow_mut();
        if cache.failed || !*cache.heavy.entry(idx).or_insert_with(|| self.heavy_page(idx)) {
            return None;
        }
        if cache.copy.is_none() {
            let changed = std::mem::take(&mut cache.changed);
            match self.flat_copy(&changed) {
                Some(c) => cache.copy = Some(c),
                None => {
                    log::warn!("No se pudo preparar la copia aplanada para dibujar");
                    cache.failed = true;
                    return None;
                }
            }
        }
        let page = cache.copy.as_mut()?.page(idx);
        (!page.is_null()).then_some(page)
    }

    /// Cambiaron las anotaciones de la página `page`: la copia aplanada ya
    /// no vale.
    pub(super) fn flat_changed(&self, page: usize) {
        let mut cache = self.flat.borrow_mut();
        let mut changed = std::mem::take(&mut cache.changed);
        changed.insert(page);
        *cache = FlatCache { changed, ..FlatCache::default() };
    }

    /// Se dibuja aplanada (para las pruebas y para comparar).
    pub fn draws_flattened(&self, idx: usize) -> bool {
        self.flat_page(idx).is_some()
    }

    /// Dibujar las páginas pesadas aplanadas (por defecto) o como siempre.
    pub fn set_flat_rendering(&mut self, on: bool) {
        self.flat_enabled = on;
        let changed = std::mem::take(&mut self.flat.borrow_mut().changed);
        *self.flat.borrow_mut() = FlatCache { changed, ..FlatCache::default() };
    }

    fn heavy_page(&self, idx: usize) -> bool {
        // Con capas ocultas no: aplanar mostraría también lo de esas capas.
        if self._data.windows(4).any(|w| w == b"/OFF") {
            return false;
        }
        let page = self.page(idx);
        if page.is_null() {
            return false;
        }
        unsafe {
            let n = sys::FPDFPage_GetAnnotCount(page);
            if n < HEAVY_ANNOTS {
                return false;
            }
            (0..n).all(|i| {
                let a = sys::FPDFPage_GetAnnot(page, i);
                if a.is_null() {
                    return true;
                }
                let widget = sys::FPDFAnnot_GetSubtype(a) as u32 == sys::FPDF_ANNOT_WIDGET;
                sys::FPDFPage_CloseAnnot(a);
                !widget
            })
        }
    }

    /// El documento tal como está ahora, abierto otra vez solo para dibujar.
    /// PDFium hace el dibujo (`/AP`) de una anotación nueva la primera vez
    /// que la pinta, y sin él no se aplana: antes de guardar se pintan las
    /// páginas `changed`.
    fn flat_copy(&self, changed: &HashSet<usize>) -> Option<FlatCopy> {
        for &idx in changed {
            let page = self.page(idx);
            if page.is_null() {
                continue;
            }
            unsafe {
                let bmp = sys::FPDFBitmap_Create(1, 1, 0);
                if !bmp.is_null() {
                    sys::FPDF_RenderPageBitmap(bmp, page, 0, 0, 1, 1, 0, sys::FPDF_ANNOT as c_int);
                    sys::FPDFBitmap_Destroy(bmp);
                }
            }
        }
        let bytes = crate::pdfium::pages::save_doc(self.doc, true, self._data.len()).ok()?.into_boxed_slice();
        let pw = self.password.as_deref().map(|p| std::ffi::CString::new(p).unwrap_or_default());
        let doc = unsafe { sys::FPDF_LoadMemDocument64(bytes.as_ptr() as *const c_void, bytes.len(), pw.as_ref().map_or(std::ptr::null(), |c| c.as_ptr())) };
        (!doc.is_null()).then(|| FlatCopy { doc, pages: HashMap::new(), _bytes: bytes })
    }
}
