// Copia il gioco nell'app:
//  - scrive il numero di build (serve per l'avviso di aggiornamento)
//  - usa i font inclusi (fonts/) al posto di Google Fonts, così la grafica è uguale anche senza internet
const fs = require('fs'), path = require('path');
const build = parseInt(process.env.GITHUB_RUN_NUMBER || '0', 10) || 0;
let html = fs.readFileSync(path.join(__dirname, '..', 'index.html'), 'utf8');
const swap = (a, b) => { if (!html.includes(a)) throw new Error('non trovato in index.html: ' + a); html = html.replace(a, b); };
swap('const TV_BUILD = 0;', 'const TV_BUILD = ' + build + ';');
const gf = html.match(/<link rel="preconnect" href="https:\/\/fonts\.googleapis\.com">\s*<link href="https:\/\/fonts\.googleapis\.com\/css2[^"]*" rel="stylesheet">/);
if (!gf) throw new Error('link a Google Fonts non trovato in index.html');
html = html.replace(gf[0], '<link href="fonts/fonts.css" rel="stylesheet">');
const www = path.join(__dirname, 'www');
fs.mkdirSync(path.join(www, 'fonts'), { recursive: true });
for (const f of fs.readdirSync(path.join(__dirname, 'fonts'))) fs.copyFileSync(path.join(__dirname, 'fonts', f), path.join(www, 'fonts', f));
fs.writeFileSync(path.join(www, 'index.html'), html);
console.log('www pronto, build', build);
