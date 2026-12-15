/**
 * GPU-accelerated YUV420 planar -> RGB renderer on WebGL1/WebGL2 <canvas>,
 * with automatic 2D Canvas fallback if WebGL is unavailable.
 */
export class YuvCanvasRenderer {
  private readonly canvas: HTMLCanvasElement;
  private gl: WebGLRenderingContext | null = null;
  private yTex: WebGLTexture | null = null;
  private uTex: WebGLTexture | null = null;
  private vTex: WebGLTexture | null = null;
  private ctx2d: CanvasRenderingContext2D | null = null;
  private imgData: ImageData | null = null;

  constructor(canvas: HTMLCanvasElement) {
    this.canvas = canvas;
    this.initWebGL();
  }

  private initWebGL(): void {
    const gl =
      (this.canvas.getContext('webgl2', { alpha: false, antialias: false, preserveDrawingBuffer: true }) as WebGLRenderingContext | null) ||
      (this.canvas.getContext('webgl', { alpha: false, antialias: false, preserveDrawingBuffer: true }) as WebGLRenderingContext | null);
    if (!gl) {
      this.ctx2d = this.canvas.getContext('2d');
      return;
    }

    const vsSrc = `
      attribute vec2 aPos;
      attribute vec2 aTex;
      varying vec2 vTex;
      void main() {
        gl_Position = vec4(aPos, 0.0, 1.0);
        vTex = aTex;
      }
    `;
    const fsSrc = `
      precision mediump float;
      varying vec2 vTex;
      uniform sampler2D uY;
      uniform sampler2D uU;
      uniform sampler2D uV;
      void main() {
        float y = texture2D(uY, vTex).r;
        float u = texture2D(uU, vTex).r - 0.5;
        float v = texture2D(uV, vTex).r - 0.5;
        float r = y + 1.402 * v;
        float g = y - 0.344136 * u - 0.714136 * v;
        float b = y + 1.772 * u;
        gl_FragColor = vec4(clamp(vec3(r, g, b), 0.0, 1.0), 1.0);
      }
    `;

    const vs = this.compile(gl, gl.VERTEX_SHADER, vsSrc);
    const fs = this.compile(gl, gl.FRAGMENT_SHADER, fsSrc);
    if (!vs || !fs) {
      this.ctx2d = this.canvas.getContext('2d');
      return;
    }

    const prog = gl.createProgram()!;
    gl.attachShader(prog, vs);
    gl.attachShader(prog, fs);
    gl.linkProgram(prog);
    if (!gl.getProgramParameter(prog, gl.LINK_STATUS)) {
      this.ctx2d = this.canvas.getContext('2d');
      return;
    }
    gl.useProgram(prog);

    const quad = new Float32Array([
      -1, -1, 0, 1,
       1, -1, 1, 1,
      -1,  1, 0, 0,
       1,  1, 1, 0,
    ]);
    const buf = gl.createBuffer();
    gl.bindBuffer(gl.ARRAY_BUFFER, buf);
    gl.bufferData(gl.ARRAY_BUFFER, quad, gl.STATIC_DRAW);

    const aPos = gl.getAttribLocation(prog, 'aPos');
    const aTex = gl.getAttribLocation(prog, 'aTex');
    gl.enableVertexAttribArray(aPos);
    gl.vertexAttribPointer(aPos, 2, gl.FLOAT, false, 16, 0);
    gl.enableVertexAttribArray(aTex);
    gl.vertexAttribPointer(aTex, 2, gl.FLOAT, false, 16, 8);

    this.yTex = this.createPlaneTexture(gl, 0, gl.getUniformLocation(prog, 'uY'));
    this.uTex = this.createPlaneTexture(gl, 1, gl.getUniformLocation(prog, 'uU'));
    this.vTex = this.createPlaneTexture(gl, 2, gl.getUniformLocation(prog, 'uV'));

    gl.pixelStorei(gl.UNPACK_ALIGNMENT, 1);
    this.gl = gl;
  }

  private compile(gl: WebGLRenderingContext, type: number, src: string): WebGLShader | null {
    const shader = gl.createShader(type);
    if (!shader) return null;
    gl.shaderSource(shader, src);
    gl.compileShader(shader);
    if (!gl.getShaderParameter(shader, gl.COMPILE_STATUS)) {
      gl.deleteShader(shader);
      return null;
    }
    return shader;
  }

  private createPlaneTexture(gl: WebGLRenderingContext, unit: number, loc: WebGLUniformLocation | null): WebGLTexture {
    const tex = gl.createTexture()!;
    gl.activeTexture(gl.TEXTURE0 + unit);
    gl.bindTexture(gl.TEXTURE_2D, tex);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
    gl.uniform1i(loc, unit);
    return tex;
  }

  public render(yuv: Uint8Array, width: number, height: number): void {
    if (this.canvas.width !== width || this.canvas.height !== height) {
      this.canvas.width = width;
      this.canvas.height = height;
    }

    const ySize = width * height;
    const uvW = width >> 1;
    const uvH = height >> 1;
    const uvSize = uvW * uvH;

    if (this.gl && this.yTex && this.uTex && this.vTex) {
      const gl = this.gl;
      gl.viewport(0, 0, width, height);

      gl.activeTexture(gl.TEXTURE0);
      gl.bindTexture(gl.TEXTURE_2D, this.yTex);
      gl.texImage2D(gl.TEXTURE_2D, 0, gl.LUMINANCE, width, height, 0, gl.LUMINANCE, gl.UNSIGNED_BYTE, yuv.subarray(0, ySize));

      gl.activeTexture(gl.TEXTURE1);
      gl.bindTexture(gl.TEXTURE_2D, this.uTex);
      gl.texImage2D(gl.TEXTURE_2D, 0, gl.LUMINANCE, uvW, uvH, 0, gl.LUMINANCE, gl.UNSIGNED_BYTE, yuv.subarray(ySize, ySize + uvSize));

      gl.activeTexture(gl.TEXTURE2);
      gl.bindTexture(gl.TEXTURE_2D, this.vTex);
      gl.texImage2D(gl.TEXTURE_2D, 0, gl.LUMINANCE, uvW, uvH, 0, gl.LUMINANCE, gl.UNSIGNED_BYTE, yuv.subarray(ySize + uvSize, ySize + uvSize * 2));

      gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
      return;
    }

    if (this.ctx2d) {
      if (!this.imgData || this.imgData.width !== width || this.imgData.height !== height) {
        this.imgData = this.ctx2d.createImageData(width, height);
      }
      const rgba = this.imgData.data;
      const uOffset = ySize;
      const vOffset = ySize + uvSize;
      for (let j = 0; j < height; j++) {
        const yRow = j * width;
        const uvRow = (j >> 1) * uvW;
        for (let i = 0; i < width; i++) {
          const y = yuv[yRow + i];
          const u = yuv[uOffset + uvRow + (i >> 1)] - 128;
          const v = yuv[vOffset + uvRow + (i >> 1)] - 128;
          const p = (yRow + i) * 4;
          rgba[p] = Math.max(0, Math.min(255, y + 1.402 * v));
          rgba[p + 1] = Math.max(0, Math.min(255, y - 0.344136 * u - 0.714136 * v));
          rgba[p + 2] = Math.max(0, Math.min(255, y + 1.772 * u));
          rgba[p + 3] = 255;
        }
      }
      this.ctx2d.putImageData(this.imgData, 0, 0);
    }
  }
}
