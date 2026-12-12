"use strict";
/*
 * Flat-lay garment drawings for items without a photo.
 * One silhouette per garment kind, tinted with the item's own color and overlaid with its pattern
 * (check / stripe), so a closet without photos still reads like a closet, not a list of icons.
 */
const GarmentArt = (() => {
  const SHAPES = {
    tee: {
      body: "M34 16 L44 11 Q50 17 56 11 L66 16 L84 31 L75 42 L67 35 L67 99 L33 99 L33 35 L25 42 L16 31 Z",
      lines: ["M44 11 Q50 19 56 11", "M33 93 L67 93"],
    },
    knit: {
      body: "M34 16 L44 11 Q50 17 56 11 L66 16 L80 28 L90 86 L80 89 L68 40 L68 99 L32 99 L32 40 L20 89 L10 86 L20 28 Z",
      lines: ["M43 12 Q50 21 57 12", "M11 82 L21 85", "M79 85 L89 82", "M32 92 L68 92"],
    },
    hoodie: {
      body: "M34 16 Q38 4 50 4 Q62 4 66 16 L80 28 L90 86 L80 89 L68 40 L68 99 L32 99 L32 40 L20 89 L10 86 L20 28 Z",
      lines: ["M40 16 Q50 26 60 16", "M38 70 L62 70 L65 86 L35 86 Z", "M32 93 L68 93"],
    },
    shirt: {
      body: "M34 16 L44 11 L50 20 L56 11 L66 16 L80 28 L90 86 L80 89 L68 40 L68 99 L32 99 L32 40 L20 89 L10 86 L20 28 Z",
      lines: ["M44 11 L50 22 L56 11", "M50 22 L50 99", "M11 82 L21 85", "M79 85 L89 82"],
      dots: [[50, 34], [50, 50], [50, 66], [50, 82]],
    },
    pants: {
      body: "M30 10 L70 10 L74 102 L56 102 L50 42 L44 102 L26 102 Z",
      lines: ["M30 17 L70 17", "M50 17 L50 34", "M36 17 L35 26"],
    },
    shorts: {
      body: "M28 22 L72 22 L77 70 L55 70 L50 46 L45 70 L23 70 Z",
      lines: ["M28 29 L72 29", "M50 29 L50 42"],
    },
    skirt: {
      body: "M36 16 L64 16 L80 92 L20 92 Z",
      lines: ["M36 23 L64 23"],
      pleats: ["M43 23 L35 92", "M50 23 L50 92", "M57 23 L65 92"],
    },
    dress: {
      body: "M41 8 L46 8 Q50 14 54 8 L59 8 L62 30 L57 44 L78 102 L22 102 L43 44 L38 30 Z",
      lines: ["M43 44 L57 44"],
    },
    coat: {
      body: "M33 12 L45 8 L50 34 L55 8 L67 12 L86 88 L77 92 L69 48 L70 104 L30 104 L31 48 L23 92 L14 88 Z",
      lines: ["M45 8 L42 30 L50 34", "M55 8 L58 30 L50 34", "M50 34 L50 104", "M31 76 L45 76", "M55 76 L69 76"],
      dots: [[46, 50], [46, 64]],
    },
    jacket: {
      body: "M33 12 L45 8 L50 30 L55 8 L67 12 L84 80 L75 84 L68 44 L68 86 L32 86 L32 44 L25 84 L16 80 Z",
      lines: ["M45 8 L42 26 L50 30", "M55 8 L58 26 L50 30", "M50 30 L50 86"],
      dots: [[46, 48], [46, 62]],
    },
    puffer: {
      body: "M33 14 Q38 6 50 8 Q62 6 67 14 L84 72 L75 76 L69 44 L69 88 L31 88 L31 44 L25 76 L16 72 Z",
      lines: ["M50 10 L50 88", "M31 32 L69 32", "M31 46 L69 46", "M31 60 L69 60", "M31 74 L69 74"],
    },
    sneaker: {
      view: "4 26 96 76",
      body: "M12 78 L12 58 Q16 50 26 52 L44 56 Q56 58 64 66 L84 70 Q92 72 92 80 L92 84 L12 84 Z",
      lines: ["M12 78 L92 78", "M34 56 L38 64", "M42 57 L45 65", "M50 59 L52 66"],
    },
    loafer: {
      view: "2 36 96 66",
      body: "M10 76 Q10 62 26 62 L52 62 Q64 62 74 68 L88 72 Q94 74 92 82 L10 82 Z",
      lines: ["M10 76 L92 76", "M40 62 Q48 70 58 63"],
    },
    bag: {
      body: "M24 46 Q24 42 28 42 L72 42 Q76 42 76 46 L78 88 Q78 92 74 92 L26 92 Q22 92 22 88 Z",
      lines: ["M23 58 L77 58"],
      strap: "M30 42 Q50 4 70 42",
    },
    cap: {
      view: "10 20 90 72",
      body: "M22 70 Q22 38 50 38 Q78 38 78 70 Z",
      lines: ["M50 38 L50 70", "M70 70 Q86 70 94 76 L70 76"],
    },
    hanger: { strap: "M50 34 Q50 24 56 24 Q61 24 61 29 Q61 34 50 38 L14 66 L86 66 L50 38" },
  };

  function kind(item) {
    const t = `${item.subcategory || ""} ${item.title || ""}`;
    const has = (re) => re.test(t);
    switch (item.category) {
      case "TOP":
        if (has(/후드/)) return "hoodie";
        if (has(/(^|[^티])셔츠|블라우스|남방/)) return "shirt";
        if (has(/니트|맨투맨|스웨터|카디건|트레이닝|긴팔|가디건/)) return "knit";
        return "tee";
      case "BOTTOM":
        if (has(/스커트|치마/)) return "skirt";
        if (has(/반바지|쇼츠|숏/)) return "shorts";
        return "pants";
      case "OUTER":
        if (has(/패딩|푸퍼|다운/)) return "puffer";
        if (has(/재킷|자켓|블레이저|카디건/)) return "jacket";
        return "coat";
      case "DRESS": return "dress";
      case "SHOES": return has(/구두|더비|로퍼|힐|부츠|슈즈/) ? "loafer" : "sneaker";
      case "BAG": return "bag";
      case "ACC": return "cap";
      default: return "hanger";
    }
  }

  function tone(hex) {
    const n = parseInt((hex || "#cfcfcf").slice(1), 16);
    const lum = 0.299 * (n >> 16) + 0.587 * ((n >> 8) & 255) + 0.114 * (n & 255);
    return lum < 110
      ? { detail: "rgba(255,255,255,.42)", edge: "rgba(0,0,0,.55)" }
      : { detail: "rgba(30,36,34,.30)", edge: "rgba(30,36,34,.42)" };
  }

  let seq = 0;

  function svg(item) {
    const k = kind(item);
    const s = SHAPES[k];
    const fill = item.swatch || "#cfcfcf";
    const { detail, edge } = tone(fill);
    const id = `ga${++seq}`;
    const pattern = item.pattern || "";
    const lines = [...(s.lines || []), ...(k === "skirt" && /플리츠|주름/.test(`${item.subcategory} ${item.title}`) ? s.pleats : [])];
    let overlay = "";
    if (s.body && /체크|깅엄|타탄/.test(pattern)) {
      const grid = [];
      for (let v = 6; v < 110; v += 8) grid.push(`M${v} 0 L${v} 110`, `M0 ${v} L100 ${v}`);
      overlay = `<path d="${grid.join(" ")}" stroke="${detail}" stroke-width="1.6" clip-path="url(#${id})"/>`;
    } else if (s.body && /스트라이프|줄무늬/.test(pattern)) {
      const rows = [];
      for (let v = 8; v < 110; v += 7) rows.push(`M0 ${v} L100 ${v}`);
      overlay = `<path d="${rows.join(" ")}" stroke="${detail}" stroke-width="2.2" clip-path="url(#${id})"/>`;
    }
    return `<svg viewBox="${s.view || "0 0 100 110"}" class="garment-art" role="img" aria-label="${(item.title || "").replace(/"/g, "")}">
      ${s.body ? `<defs><clipPath id="${id}"><path d="${s.body}"/></clipPath></defs>` : ""}
      ${s.strap ? `<path d="${s.strap}" fill="none" stroke="${s.body ? fill : edge}" stroke-width="${s.body ? 3.2 : 2.4}" stroke-linecap="round" stroke-linejoin="round"/>` : ""}
      ${s.body ? `<path d="${s.body}" fill="${fill}" stroke="${edge}" stroke-width="1.1" stroke-linejoin="round"/>` : ""}
      ${overlay}
      ${lines.length ? `<path d="${lines.join(" ")}" fill="none" stroke="${detail}" stroke-width="1.3" stroke-linecap="round"/>` : ""}
      ${(s.dots || []).map(([x, y]) => `<circle cx="${x}" cy="${y}" r="1.6" fill="${detail}"/>`).join("")}
    </svg>`;
  }

  return { svg, kind };
})();
