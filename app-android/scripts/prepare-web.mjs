// Copia la PWA (index.html e icone della radice del repo) in www/ e aggiunge capacitor.js,
// così l'app Android usa lo stesso identico codice del sito.
import {mkdirSync, copyFileSync, readFileSync, writeFileSync, rmSync} from "node:fs";
import {dirname, join} from "node:path";
import {fileURLToPath} from "node:url";
const here = dirname(fileURLToPath(import.meta.url));
const root = join(here, "..", "..");
const www = join(here, "..", "www");
rmSync(www, {recursive: true, force: true});
mkdirSync(www, {recursive: true});
for (const f of ["icon-192.png", "icon-512.png", "manifest.webmanifest", "sfondo-oggi.webp"]) copyFileSync(join(root, f), join(www, f));
copyFileSync(join(here, "..", "node_modules/@capacitor/core/dist/capacitor.js"), join(www, "capacitor.js"));
copyFileSync(join(here, "..", "privacypolicy.html"), join(www, "privacypolicy.html"));
let html = readFileSync(join(root, "index.html"), "utf8");
if (!html.includes("<script")) throw new Error("index.html inatteso");
html = html.replace("<script", '<script src="capacitor.js"></script>\n<script');
writeFileSync(join(www, "index.html"), html);
console.log("www pronto");
