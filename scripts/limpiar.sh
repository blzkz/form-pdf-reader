#!/usr/bin/env bash
# Limpia lo que se acumula al compilar, sin tocar nada que no se regenere
# solo (PDFium y los modelos de vendor/, dist/ y el código).
#
#   scripts/limpiar.sh          # ligera, para usarla mientras se trabaja:
#                               # cachés incrementales, ejemplos, restos de
#                               # makepkg y las copias viejas de lo propio
#   scripts/limpiar.sh --todo   # al acabar de trabajar: todo target/ (cargo
#                               # clean) y la build de Android
#
# Qué se acumula y por qué se limpia así:
# - Recompilarlo todo desde cero tarda menos de un minuto (medido: 47 s la
#   compilación, las pruebas y clippy), y lo imprescindible ocupa unos
#   3 GB: no compensa guardar target/ entre una tanda de trabajo y otra.
# - Cargo nunca borra las versiones viejas de lo que compila. Cada cambio
#   de versión o de dependencias deja otra copia de los binarios del
#   proyecto (unos 100 MB cada uno): la limpieza ligera borra las que
#   llevan más de LIMPIAR_DIAS (1) días sin recompilarse. Si alguna seguía
#   en uso, se vuelve a compilar sola; las dependencias no se tocan.
# - Las copias viejas de las dependencias no se distinguen de las vivas:
#   si con todo target/ pasa de LIMPIAR_LIMITE_GB (8) GB, se vacía entero
#   (con Windows, Android y release compilados ronda los 6 GB).
set -euo pipefail
cd "$(dirname "$0")/.."

LIMITE=${LIMPIAR_LIMITE_GB:-8}
DIAS=${LIMPIAR_DIAS:-1}
MODO=${1:-}
gb() { du -s --block-size=1G "$1" 2>/dev/null | cut -f1 || echo 0; }
mb() { du -sm "$1" 2>/dev/null | cut -f1 || echo 0; }

# Cargo bloquea target/<perfil>/.cargo-lock mientras compila: si otra sesión
# está compilando, no se toca nada (borrarle los ficheros la rompería).
for lock in target/*/.cargo-lock target/*/*/.cargo-lock; do
  if [[ -e "$lock" ]] && ! flock -n "$lock" true; then
    echo "Cargo está compilando ($lock): no se limpia ahora."
    exit 0
  fi
done

antes=$(mb target)

# Las copias de los binarios y bibliotecas del proyecto (no de sus
# dependencias) que llevan DIAS días sin recompilarse. Lo propio se
# reconoce por su fichero .d, que nombra fuentes de crates/; cada copia
# lleva su huella en el nombre, y con ella van sus ficheros y su registro
# en .fingerprint.
viejas_propias() {
  local perfil deps d huella
  for deps in target/*/deps target/*/*/deps; do
    [[ -d "$deps" ]] || continue
    perfil=$(dirname "$deps")
    for d in "$deps"/*.d; do
      [[ -e "$d" ]] || continue
      grep -qE '^[^ ]+: (\./)?crates/' "$d" || continue
      huella=$(basename "$d" .d)
      huella=${huella##*-}
      [[ "$huella" =~ ^[0-9a-f]{16}$ ]] || continue
      # ¿Algún fichero de esta copia es reciente?
      [[ -n $(find "$deps" -maxdepth 1 -name "*-$huella*" -mtime "-$DIAS" -print -quit) ]] && continue
      rm -rf "$deps"/*-"$huella" "$deps"/*-"$huella".* "$perfil"/.fingerprint/*-"$huella"
    done
  done
}

if [[ "$MODO" == --todo ]]; then
  cargo clean -q
  rm -rf android/app/build android/build
else
  # Lo que cargo vuelve a generar en la próxima compilación sin recompilar
  # las dependencias.
  rm -rf target/*/incremental target/*/*/incremental target/*/examples target/*/*/examples
  # Restos de makepkg (los PKGBUILD de packaging/).
  rm -rf packaging/src packaging/pkg
  viejas_propias
  if [[ -d target && $(gb target) -ge $LIMITE ]]; then
    echo "target/ sigue por encima de $LIMITE GB: cargo clean"
    cargo clean -q
  fi
fi

echo "target/: ${antes} MB → $(mb target) MB"
