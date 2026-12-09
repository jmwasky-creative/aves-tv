(function (root) {
  "use strict";

  var EXP = new Uint8Array(512);
  var LOG = new Uint8Array(256);
  (function initGf() {
    var v = 1;
    for (var i = 0; i < 255; i++) {
      EXP[i] = v;
      LOG[v] = i;
      v <<= 1;
      if (v & 256) v ^= 0x11d;
    }
    for (var j = 255; j < 512; j++) EXP[j] = EXP[j - 255];
  })();

  function gfMul(a, b) {
    return a && b ? EXP[LOG[a] + LOG[b]] : 0;
  }

  function rsGenerator(degree) {
    var poly = [1];
    for (var i = 0; i < degree; i++) {
      var next = new Array(poly.length + 1).fill(0);
      var factor = EXP[i];
      for (var j = 0; j < poly.length; j++) {
        next[j] ^= poly[j];
        next[j + 1] ^= gfMul(poly[j], factor);
      }
      poly = next;
    }
    return poly;
  }

  function rsEncode(data, ecLen) {
    var gen = rsGenerator(ecLen);
    var res = new Uint8Array(ecLen);
    for (var i = 0; i < data.length; i++) {
      var factor = data[i] ^ res[0];
      for (var j = 0; j < ecLen - 1; j++) res[j] = res[j + 1];
      res[ecLen - 1] = 0;
      if (factor !== 0) {
        for (var k = 0; k < ecLen; k++) res[k] ^= gfMul(gen[k + 1], factor);
      }
    }
    return res;
  }

  // [version, dataPerBlock, ecPerBlock, blocks, alignCenters] for ECC Level M
  var SPECS = [
    null,
    [1, 16, 10, 1, []],
    [2, 28, 16, 1, [6, 18]],
    [3, 44, 26, 1, [6, 22]],
    [4, 32, 18, 2, [6, 26]],
    [5, 43, 24, 2, [6, 30]],
    [6, 27, 16, 4, [6, 34]],
  ];

  function utf8Bytes(text) {
    if (typeof TextEncoder !== "undefined") {
      return Array.from(new TextEncoder().encode(text));
    }
    var s = unescape(encodeURIComponent(text));
    var out = new Array(s.length);
    for (var i = 0; i < s.length; i++) out[i] = s.charCodeAt(i) & 0xff;
    return out;
  }

  function encodeMatrix(text) {
    var bytes = utf8Bytes(String(text || ""));
    var spec = null;
    for (var v = 1; v < SPECS.length; v++) {
      var cap = SPECS[v][1] * SPECS[v][3];
      if (bytes.length + 2 <= cap) {
        spec = SPECS[v];
        break;
      }
    }
    if (!spec) throw new Error("QR payload too long: " + bytes.length);

    var version = spec[0];
    var dataPerBlock = spec[1];
    var ecPerBlock = spec[2];
    var blocks = spec[3];
    var align = spec[4];
    var totalData = dataPerBlock * blocks;

    var bits = [];
    function pushBits(val, len) {
      for (var i = len - 1; i >= 0; i--) bits.push((val >>> i) & 1);
    }
    pushBits(4, 4); // Byte mode
    pushBits(bytes.length, 8); // Char count (V1-V9)
    for (var bi = 0; bi < bytes.length; bi++) pushBits(bytes[bi], 8);
    var remTerminator = Math.min(4, totalData * 8 - bits.length);
    for (var ti = 0; ti < remTerminator; ti++) bits.push(0);
    while (bits.length % 8 !== 0) bits.push(0);

    var codewords = new Uint8Array(totalData);
    for (var ci = 0; ci < bits.length / 8; ci++) {
      var byteVal = 0;
      for (var b = 0; b < 8; b++) byteVal = (byteVal << 1) | bits[ci * 8 + b];
      codewords[ci] = byteVal;
    }
    var pad = [0xec, 0x11];
    for (var pi = bits.length / 8, k = 0; pi < totalData; pi++, k++) {
      codewords[pi] = pad[k & 1];
    }

    var dataBlocks = [];
    var ecBlocks = [];
    for (var blk = 0; blk < blocks; blk++) {
      var slice = codewords.subarray(blk * dataPerBlock, (blk + 1) * dataPerBlock);
      dataBlocks.push(slice);
      ecBlocks.push(rsEncode(slice, ecPerBlock));
    }
    var stream = [];
    for (var di = 0; di < dataPerBlock; di++) {
      for (var db = 0; db < blocks; db++) stream.push(dataBlocks[db][di]);
    }
    for (var ei = 0; ei < ecPerBlock; ei++) {
      for (var eb = 0; eb < blocks; eb++) stream.push(ecBlocks[eb][ei]);
    }

    var size = version * 4 + 17;
    var base = [];
    var reserved = [];
    for (var r = 0; r < size; r++) {
      base.push(new Uint8Array(size));
      reserved.push(new Uint8Array(size));
    }

    function setFunc(r, c, dark) {
      if (r < 0 || r >= size || c < 0 || c >= size) return;
      base[r][c] = dark ? 1 : 0;
      reserved[r][c] = 1;
    }

    function placeFinder(top, left) {
      for (var dr = -1; dr <= 7; dr++) {
        for (var dc = -1; dc <= 7; dc++) {
          var rr = top + dr;
          var cc = left + dc;
          if (rr < 0 || rr >= size || cc < 0 || cc >= size) continue;
          var inBox = dr >= 0 && dr <= 6 && dc >= 0 && dc <= 6;
          var dark = inBox && (
            dr === 0 || dr === 6 || dc === 0 || dc === 6 ||
            (dr >= 2 && dr <= 4 && dc >= 2 && dc <= 4)
          );
          setFunc(rr, cc, dark);
        }
      }
    }

    placeFinder(0, 0);
    placeFinder(0, size - 7);
    placeFinder(size - 7, 0);

    for (var i = 8; i < size - 8; i++) {
      setFunc(6, i, (i & 1) === 0);
      setFunc(i, 6, (i & 1) === 0);
    }

    for (var ar = 0; ar < align.length; ar++) {
      for (var ac = 0; ac < align.length; ac++) {
        var cy = align[ar];
        var cx = align[ac];
        if (reserved[cy][cx]) continue;
        for (var dr2 = -2; dr2 <= 2; dr2++) {
          for (var dc2 = -2; dc2 <= 2; dc2++) {
            var d = Math.max(Math.abs(dr2), Math.abs(dc2));
            setFunc(cy + dr2, cx + dc2, d !== 1);
          }
        }
      }
    }

    setFunc(4 * version + 9, 8, true); // Dark module
    for (var f = 0; f < 9; f++) {
      if (!reserved[8][f]) setFunc(8, f, false);
      if (!reserved[f][8]) setFunc(f, 8, false);
    }
    for (var f2 = 0; f2 < 8; f2++) {
      if (!reserved[8][size - 1 - f2]) setFunc(8, size - 1 - f2, false);
      if (f2 < 7 && !reserved[size - 1 - f2][8]) setFunc(size - 1 - f2, 8, false);
    }

    var bitIdx = 0;
    var totalBits = stream.length * 8;
    var up = true;
    for (var col = size - 1; col >= 1; col -= 2) {
      if (col === 6) col--;
      for (var step = 0; step < size; step++) {
        var row = up ? size - 1 - step : step;
        for (var dx = 0; dx < 2; dx++) {
          var cc = col - dx;
          if (!reserved[row][cc]) {
            var bit = 0;
            if (bitIdx < totalBits) {
              bit = (stream[bitIdx >>> 3] >>> (7 - (bitIdx & 7))) & 1;
              bitIdx++;
            }
            base[row][cc] = bit;
          }
        }
      }
      up = !up;
    }

    var bestMask = 0;
    var bestPenalty = Infinity;
    var bestGrid = null;

    for (var mask = 0; mask < 8; mask++) {
      var g = new Array(size);
      for (var r2 = 0; r2 < size; r2++) {
        g[r2] = new Uint8Array(base[r2]);
        for (var c2 = 0; c2 < size; c2++) {
          if (!reserved[r2][c2] && maskFn(mask, r2, c2)) g[r2][c2] ^= 1;
        }
      }
      applyFormat(g, size, mask);
      var p = penaltyScore(g, size);
      if (p < bestPenalty) {
        bestPenalty = p;
        bestMask = mask;
        bestGrid = g;
      }
    }
    return bestGrid;
  }

  function maskFn(mask, r, c) {
    switch (mask) {
      case 0: return ((r + c) & 1) === 0;
      case 1: return (r & 1) === 0;
      case 2: return c % 3 === 0;
      case 3: return (r + c) % 3 === 0;
      case 4: return (((r >>> 1) + ((c / 3) | 0)) & 1) === 0;
      case 5: return ((r * c) & 1) + ((r * c) % 3) === 0;
      case 6: return ((((r * c) & 1) + ((r * c) % 3)) & 1) === 0;
      default: return ((((r + c) & 1) + ((r * c) % 3)) & 1) === 0;
    }
  }

  function applyFormat(grid, size, mask) {
    var data = mask & 7; // ECC M = 00 -> (0 << 3) | mask
    var rem = data << 10;
    for (var i = 14; i >= 10; i--) {
      if ((rem >>> i) & 1) rem ^= 0x537 << (i - 10);
    }
    var fmt = ((data << 10) | rem) ^ 0x5412;
    for (var bit = 0; bit < 15; bit++) {
      var v = (fmt >>> bit) & 1;
      if (bit < 6) grid[bit][8] = v;
      else if (bit < 8) grid[bit + 1][8] = v;
      else grid[8][14 - bit] = v;

      if (bit < 8) grid[8][size - 1 - bit] = v;
      else grid[size - 15 + bit][8] = v;
    }
  }

  function penaltyScore(grid, size) {
    var penalty = 0;
    var darkCount = 0;
    for (var r = 0; r < size; r++) {
      var runR = 0, prevR = -1;
      var runC = 0, prevC = -1;
      for (var c = 0; c < size; c++) {
        var vr = grid[r][c];
        darkCount += vr;
        if (vr === prevR) runR++;
        else {
          if (runR >= 5) penalty += 3 + (runR - 5);
          prevR = vr;
          runR = 1;
        }
        var vc = grid[c][r];
        if (vc === prevC) runC++;
        else {
          if (runC >= 5) penalty += 3 + (runC - 5);
          prevC = vc;
          runC = 1;
        }
        if (r < size - 1 && c < size - 1) {
          var sum = vr + grid[r][c + 1] + grid[r + 1][c] + grid[r + 1][c + 1];
          if (sum === 0 || sum === 4) penalty += 3;
        }
        if (c <= size - 11) {
          if (matchFinderPattern(grid[r], c, 1) || matchFinderPattern(grid[r], c, 0)) penalty += 40;
          if (matchFinderCol(grid, c, r, 1) || matchFinderCol(grid, c, r, 0)) penalty += 40;
        }
      }
      if (runR >= 5) penalty += 3 + (runR - 5);
      if (runC >= 5) penalty += 3 + (runC - 5);
    }
    var percent = (darkCount * 100) / (size * size);
    var k = Math.floor(Math.abs(percent - 50) / 5);
    return penalty + k * 10;
  }

  function matchFinderPattern(row, c, leadZero) {
    if (leadZero) {
      return row[c] === 0 && row[c + 1] === 0 && row[c + 2] === 0 && row[c + 3] === 0 &&
        row[c + 4] === 1 && row[c + 5] === 0 && row[c + 6] === 1 && row[c + 7] === 1 &&
        row[c + 8] === 1 && row[c + 9] === 0 && row[c + 10] === 1;
    }
    return row[c] === 1 && row[c + 1] === 0 && row[c + 2] === 1 && row[c + 3] === 1 &&
      row[c + 4] === 1 && row[c + 5] === 0 && row[c + 6] === 1 && row[c + 7] === 0 &&
      row[c + 8] === 0 && row[c + 9] === 0 && row[c + 10] === 0;
  }

  function matchFinderCol(grid, r, c, leadZero) {
    if (leadZero) {
      return grid[r][c] === 0 && grid[r + 1][c] === 0 && grid[r + 2][c] === 0 && grid[r + 3][c] === 0 &&
        grid[r + 4][c] === 1 && grid[r + 5][c] === 0 && grid[r + 6][c] === 1 && grid[r + 7][c] === 1 &&
        grid[r + 8][c] === 1 && grid[r + 9][c] === 0 && grid[r + 10][c] === 1;
    }
    return grid[r][c] === 1 && grid[r + 1][c] === 0 && grid[r + 2][c] === 1 && grid[r + 3][c] === 1 &&
      grid[r + 4][c] === 1 && grid[r + 5][c] === 0 && grid[r + 6][c] === 1 && grid[r + 7][c] === 0 &&
      grid[r + 8][c] === 0 && grid[r + 9][c] === 0 && grid[r + 10][c] === 0;
  }

  function toSvg(text) {
    var grid = encodeMatrix(text);
    var n = grid.length;
    var q = 4;
    var total = n + q * 2;
    var d = [];
    for (var r = 0; r < n; r++) {
      var row = grid[r];
      var c = 0;
      while (c < n) {
        if (!row[c]) { c++; continue; }
        var start = c;
        while (c < n && row[c]) c++;
        d.push("M" + (start + q) + "," + (r + q) + "h" + (c - start) + "v1h-" + (c - start) + "z");
      }
    }
    return '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ' + total + " " + total +
      '" shape-rendering="crispEdges" role="img" aria-label="扫码传图二维码">' +
      '<rect width="' + total + '" height="' + total + '" fill="#ffffff"/>' +
      '<path d="' + d.join("") + '" fill="#000000"/></svg>';
  }

  root.AvesQr = {
    toSvg: toSvg,
    encodeMatrix: encodeMatrix,
  };
})(typeof window !== "undefined" ? window : globalThis);
