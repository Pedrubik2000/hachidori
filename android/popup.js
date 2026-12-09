(() => {
  const src = document.getElementById("src");
  let shown = false;
  let waiting = null;

  const hidden = () => {
    shown = false;
    clearTimeout(waiting);
    HachidoriNative.popupHidden();
  };
  addEventListener("hachidori-popup-shown", () => { shown = true; clearTimeout(waiting); });
  addEventListener("hachidori-popup-hidden", hidden);

  const tap = (target, x, y) => {
    const point = { bubbles: true, pointerType: "touch", isPrimary: true, pointerId: 1, clientX: x, clientY: y };
    target.dispatchEvent(new PointerEvent("pointerdown", point));
    target.dispatchEvent(new PointerEvent("pointerup", point));
  };

  window.hdHidePopup = () => {
    src.textContent = "";
    tap(document.body, 1, 1);
  };

  window.hdShowPopup = async ({ sentence, offset, rect, dark }) => {
    document.documentElement.style.colorScheme = dark ? "dark" : "light";
    while (!window.HDReaderReady) await new Promise(resolve => setTimeout(resolve, 50));
    await window.HDReaderReady;
    do await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
    while (innerWidth === 0);
    const dpr = devicePixelRatio;
    src.textContent = sentence;
    src.style.fontSize = `${rect.height / dpr / 1.2}px`;
    src.style.left = "0px";
    src.style.top = "0px";
    const range = document.createRange();
    range.setStart(src.firstChild, offset);
    range.setEnd(src.firstChild, offset + 1);
    const box = range.getBoundingClientRect();
    src.style.left = `${rect.left / dpr - box.left}px`;
    src.style.top = `${rect.top / dpr - box.top}px`;
    const placed = range.getBoundingClientRect();
    tap(src, placed.left + placed.width / 2, placed.top + placed.height / 2);
    clearTimeout(waiting);
    waiting = setTimeout(() => { if (!shown) hidden(); }, 15000);
  };
})();
