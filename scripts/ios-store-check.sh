#!/usr/bin/env bash
# ios-store-check.sh — ¿lleva este build iOS algo de pagos o donaciones? (CONVENCIONES §16.5)
#
#   native/scripts/ios-store-check.sh <App.xcarchive | App.app>
#
# Lo corre ios-build.sh ANTES de subir: si sale algo, no se sube. Mira el binario y todos los
# recursos (strings, JSON de i18n, bundles de paquetes), porque lo que no se usa también viaja y un
# revisor de Apple lo encuentra igual. En iOS lo de pagos se QUITA del código, no se esconde.
# Existe porque App Store rechazó Cancionero 0.1.13 (2.5.19, 2026-12-09) por la moneda de Ko-fi.
set -euo pipefail
[ $# -eq 1 ] || { echo "uso: ios-store-check.sh <App.xcarchive | App.app>" >&2; exit 2; }
target=$1
if [ -d "$target/Products/Applications" ]; then app=$(ls -d "$target"/Products/Applications/*.app | head -1); else app=$target; fi
[ -d "$app" ] || { echo "ios-store-check: no app bundle in $target" >&2; exit 2; }

# Dominios que cobran y palabras de donar/pagar, en es y en.
pattern='ko-?fi\.com|\bko-fi\b|\bkofi\b|paypal|patreon|payphone|buymeacoffee|stripe\.com|names\.dotrino\.com|accounts\.dotrino\.com|\bdonar\b|\bdonate\b|\bdonations?\b|\bdonaci[oó]n(es)?\b|\bsuscr[ií]bete\b|\bsubscribe now\b'

hits=$(LC_ALL=C grep -r -a -o -i -E "$pattern" "$app" 2>/dev/null | sed "s|^$app/||" | sort | uniq -c | sort -rn || true)
if [ -n "$hits" ]; then
  echo "ios-store-check: FALLA — $(basename "$app") lleva contenido de pagos o donaciones (CONVENCIONES §16.5):" >&2
  echo "$hits" >&2
  exit 1
fi
echo "ios-store-check: ok — $(basename "$app") sin pagos ni donaciones"
