"use strict";

const message = document.getElementById("lami-message");
const formulas = new Map();
let page = 0;
let displayBlocks = [];
let frame = 0;
let measuredWidth = 0;
let reportedHeight = 0;
let renderedMarkdown = null;
let renderedFontSize = 0;

function typeset(formula) {
    const displayMode = formula.classList.contains("math-block");
    const tex = formula.dataset.tex;
    const key = (displayMode ? "display:" : "inline:") + tex;
    try {
        let html = formulas.get(key);
        if (html === undefined) {
            html = katex.renderToString(tex, {
                displayMode,
                throwOnError: true,
                trust: false,
                strict: "ignore",
                maxExpand: 200,
                maxSize: 20
            });
            if (html.length <= 8192) {
                if (formulas.size === 64) formulas.delete(formulas.keys().next().value);
                formulas.set(key, html);
            }
        }
        formula.innerHTML = html;
    } catch {
        // Keep the original text if KaTeX cannot typeset this formula.
    }
    return displayMode ? formula.querySelector(".katex") : null;
}

function fitDisplayBlocks() {
    for (const { math } of displayBlocks) math.style.fontSize = "";
    // Read every natural width before writing styles so layout is computed once for the batch.
    const sizes = displayBlocks.map(({ block, math }) => {
        const width = block.clientWidth;
        const naturalWidth = block.scrollWidth;
        if (!width || naturalWidth <= width) return "";
        const fontSize = parseFloat(getComputedStyle(math).fontSize);
        return (fontSize * Math.max(0.82, width / naturalWidth)) + "px";
    });
    displayBlocks.forEach(({ math }, index) => { math.style.fontSize = sizes[index]; });
}

function measureLayout() {
    if (!page) return;
    const width = message.clientWidth;
    if (!width) return;
    if (measuredWidth !== width) {
        measuredWidth = width;
        fitDisplayBlocks();
    }
    const height = Math.ceil(message.getBoundingClientRect().height);
    if (height !== reportedHeight && document.fonts.status !== "loading") {
        reportedHeight = height;
        window.LamiMath.resize(page, height);
    }
}

function scheduleLayout() {
    if (frame) return;
    frame = requestAnimationFrame(() => {
        frame = 0;
        measureLayout();
    });
}

function replaceMarkdown(markdown) {
    const template = document.createElement("template");
    template.innerHTML = markdown;
    displayBlocks = [];
    for (const block of template.content.querySelectorAll("[data-tex]")) {
        const math = typeset(block);
        if (math) displayBlocks.push({ block, math });
    }
    message.replaceChildren(template.content);
    renderedMarkdown = markdown;
    measuredWidth = 0;
}

window.renderLamiMath = ([revision, markdown, color, link, fontSize]) => {
    page = revision;
    reportedHeight = 0;
    if (fontSize !== renderedFontSize) {
        renderedFontSize = fontSize;
        document.body.style.fontSize = fontSize + "px";
        measuredWidth = 0;
    }
    document.body.style.color = color;
    document.body.style.setProperty("--link", link);
    if (markdown !== renderedMarkdown) {
        replaceMarkdown(markdown);
    } else {
        window.getSelection()?.removeAllRanges();
        for (const { block } of displayBlocks) block.scrollLeft = 0;
    }
    scheduleLayout();
};

new ResizeObserver(scheduleLayout).observe(message);
document.fonts.addEventListener("loadingdone", () => {
    measuredWidth = 0;
    scheduleLayout();
});
window.LamiMath.ready();
