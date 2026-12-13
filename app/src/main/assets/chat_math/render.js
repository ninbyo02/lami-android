"use strict";

const message = document.getElementById("lami-message");
for (const formula of message.querySelectorAll("[data-tex]")) {
    const original = formula.textContent;
    try {
        katex.render(formula.dataset.tex, formula, {
            displayMode: formula.classList.contains("math-block"),
            throwOnError: true,
            trust: false,
            strict: "ignore",
            maxExpand: 200,
            maxSize: 20
        });
    } catch {
        formula.textContent = original;
    }
}

let lastWidth = 0;
const updateLayout = (fontsChanged = false) => {
    if (lastWidth !== message.clientWidth || fontsChanged) {
        lastWidth = message.clientWidth;
        for (const block of message.querySelectorAll(".math-block")) {
            const math = block.querySelector(".katex");
            if (!math || !block.clientWidth) {
                continue;
            }
            math.style.fontSize = "";
            if (block.scrollWidth > block.clientWidth) {
                // Keep the formula legible and leave wider steps horizontally scrollable.
                const fullSize = parseFloat(getComputedStyle(math).fontSize);
                const ratio = Math.max(0.82, block.clientWidth / block.scrollWidth);
                math.style.fontSize = (fullSize * ratio) + "px";
            }
        }
    }
    window.LamiMath.resize(Number(message.dataset.page), message.getBoundingClientRect().height);
};
new ResizeObserver(() => updateLayout()).observe(message);
document.fonts.ready.then(() => updateLayout(true));
updateLayout();
