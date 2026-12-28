// Utilidades compartidas por content/es.mjs y content/en.mjs.

export const esc = (s) =>
  String(s).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;");

// Tabla accesible dentro de un contenedor desplazable con foco de teclado.
// Las celdas son HTML de confianza (escrito en este repositorio).
export function table(headers, rows, caption) {
  const head = headers.map((h) => `<th scope="col">${h}</th>`).join("");
  const body = rows
    .map((r) => `<tr>${r.map((c, i) => (i === 0 ? `<th scope="row">${c}</th>` : `<td>${c}</td>`)).join("")}</tr>`)
    .join("\n");
  return `<section class="table-wrap" aria-label="${esc(caption)}" tabindex="0"><table>
<caption class="sr-only">${esc(caption)}</caption>
<thead><tr>${head}</tr></thead>
<tbody>
${body}
</tbody></table></section>`;
}
