// Web Worker hosting TinyH264 WASM software decoder (used on plain HTTP / non-WebCodecs browsers)
// @ts-expect-error tinyh264 ships plain ES JS without .d.ts
import { init } from 'tinyh264/es/TinyH264Worker.js';

init();
