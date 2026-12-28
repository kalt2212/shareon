// Verificación de propiedad de Google Search Console (mismo formato que securecontacts.app).
// La sirve el worker y no un fichero de public/: html_handling redirigiría /<x>.html a /<x>,
// y no es una página del sitio (queda fuera del sitemap y de las pruebas de páginas).
export const GOOGLE_VERIFICATION_PATH = "/googlea261a31bdc968f89.html";
export const GOOGLE_VERIFICATION_BODY = "google-site-verification: googlea261a31bdc968f89.html";
