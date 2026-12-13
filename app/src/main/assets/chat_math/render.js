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

const reportHeight = () => {
    window.LamiMath.resize(Number(message.dataset.page), message.getBoundingClientRect().height);
};
new ResizeObserver(reportHeight).observe(message);
reportHeight();
