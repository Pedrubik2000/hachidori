(() => {
  const src = document.getElementById("src");
  const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
  const frames = () => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
  let gen = 0;
  let shown = false;
  let timedOut = false;
  let waiting = null;
  let hiding = null;

  const tap = (target, x, y) => {
    const point = { bubbles: true, pointerType: "touch", isPrimary: true, pointerId: 1, clientX: x, clientY: y };
    target.dispatchEvent(new PointerEvent("pointerdown", point));
    target.dispatchEvent(new PointerEvent("pointerup", point));
  };

  addEventListener("hachidori-popup-shown", () => {
    shown = true;
    clearTimeout(waiting);
    clearTimeout(hiding);
    if (timedOut) {
      timedOut = false;
      HachidoriNative.popupShown();
    }
  });
  addEventListener("hachidori-popup-bounds", ({ detail: b }) => {
    const d = devicePixelRatio;
    HachidoriNative.popupBounds?.(b.left * d, b.top * d, b.width * d, b.height * d);
  });
  addEventListener("hachidori-popup-hidden", () => {
    shown = false;
    const g = gen;
    clearTimeout(hiding);
    hiding = setTimeout(() => { if (g === gen) HachidoriNative.popupHidden(); }, 150);
  });

  addEventListener("keydown", event => {
    if (event.key === "Escape" && shown) setTimeout(() => { if (!event.defaultPrevented) HachidoriNative.popupEscape?.(); });
  });

  let downOnPopup = false;
  for (const type of ["pointerdown", "pointerup", "mousedown", "mouseup", "click", "contextmenu"]) {
    addEventListener(type, event => {
      if (!event.isTrusted) return;
      const onPopup = event.composedPath().some(node => node.tagName === "HACHIDORI-HOST");
      if (type === "pointerdown") downOnPopup = onPopup;
      if (onPopup) return;
      event.stopPropagation();
      event.preventDefault();
      if (type === "pointerup" && !downOnPopup) HachidoriNative.popupTap(event.clientX * devicePixelRatio, event.clientY * devicePixelRatio);
    }, true);
  }

  window.hdHidePopup = () => {
    gen++;
    clearTimeout(waiting);
    src.textContent = "";
    tap(document.body, 1, 1);
  };

  window.hdShowPopup = async ({ sentence, offset, rect, dark, square }) => {
    const g = ++gen;
    clearTimeout(waiting);
    clearTimeout(hiding);
    timedOut = false;
    if (!sentence || offset < 0 || offset >= sentence.length) {
      HachidoriNative.popupHidden();
      return;
    }
    document.documentElement.style.colorScheme = dark ? "dark" : "light";
    document.documentElement.style.setProperty("--gsm-hoshidicts-popup-radius", square ? "0" : null);
    const deadline = Date.now() + 15000;
    while (!window.HDReaderReady) {
      await sleep(50);
      if (g !== gen) return;
      if (Date.now() > deadline) { HachidoriNative.popupGone(); return; }
    }
    await window.HDReaderReady;
    if (g !== gen) return;
    do {
      await frames();
      if (g !== gen) return;
    } while (innerWidth === 0);
    const dpr = devicePixelRatio;
    src.textContent = sentence;
    src.style.fontSize = `${rect.height / dpr / 1.2}px`;
    src.style.left = "0px";
    src.style.top = "0px";
    const range = document.createRange();
    range.setStart(src.firstChild, offset);
    range.setEnd(src.firstChild, offset + (sentence.codePointAt(offset) > 0xFFFF ? 2 : 1));
    const box = range.getBoundingClientRect();
    src.style.left = `${rect.left / dpr - box.left}px`;
    src.style.top = `${rect.top / dpr - box.top}px`;
    const placed = range.getBoundingClientRect();
    tap(src, placed.left + placed.width / 2, placed.top + placed.height / 2);
    waiting = setTimeout(() => {
      if (g !== gen || shown) return;
      timedOut = true;
      HachidoriNative.popupGone();
    }, 1500);
  };
})();
