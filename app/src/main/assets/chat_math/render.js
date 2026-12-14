"use strict";

const message = document.getElementById("lami-message");
const formulas = new Map();
const formulaCacheLimit = 256 * 1024;
let cachedCharacters = 0;
let fontsWarmed = false;
let page = 0;
let displayBlocks = [];
let frame = 0;
let measuredWidth = 0;
let reportedHeight = 0;
let renderedMarkdown = null;
let renderedBlocks = [];
let renderedFontSize = 0;

function formulaKey(tex, displayMode) {
    return (displayMode ? "display:" : "inline:") + tex;
}

function formulaMarkup(tex, displayMode) {
    const key = formulaKey(tex, displayMode);
    const cached = formulas.get(key);
    if (cached !== undefined) return cached;
    try {
        const html = katex.renderToString(tex, {
            displayMode,
            throwOnError: true,
            trust: false,
            strict: "ignore",
            maxExpand: 200,
            maxSize: 20
        });
        const size = key.length + html.length;
        if (size <= formulaCacheLimit) {
            while (formulas.size >= 64 || cachedCharacters + size > formulaCacheLimit) {
                const [oldKey, oldHtml] = formulas.entries().next().value;
                cachedCharacters -= oldKey.length + oldHtml.length;
                formulas.delete(oldKey);
            }
            formulas.set(key, html);
            cachedCharacters += size;
        }
        return html;
    } catch {
        return null;
    }
}

function formulaNodeKey(node) {
    return formulaKey(node.dataset.tex, node.classList.contains("math-block"));
}

function typeset(node) {
    const html = formulaMarkup(node.dataset.tex, node.classList.contains("math-block"));
    if (html !== null) node.innerHTML = html;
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

function replaceMarkdown(markdown, fragment) {
    if (!fragment) {
        const template = document.createElement("template");
        template.innerHTML = markdown;
        fragment = template.content;
    }
    const nextBlocks = Array.from(fragment.children);
    const nextMarkup = nextBlocks.map(node => node.outerHTML);
    let prefix = 0;
    while (prefix < nextMarkup.length && nextMarkup[prefix] === renderedBlocks[prefix]) prefix++;

    // Keep complete paragraphs attached and reuse typeset formulas in a growing paragraph.
    const reusable = new Map();
    const oldSuffix = Array.from(message.children).slice(prefix);
    for (const block of oldSuffix) {
        for (const formula of block.querySelectorAll("[data-tex]")) {
            const key = formulaNodeKey(formula);
            let matches = reusable.get(key);
            if (!matches) {
                matches = [];
                reusable.set(key, matches);
            }
            matches.push(formula);
        }
    }
    const suffix = document.createDocumentFragment();
    let displayChanged = oldSuffix.some(block => block.querySelector(".math-block"));
    for (const block of nextBlocks.slice(prefix)) {
        for (const formula of block.querySelectorAll("[data-tex]")) {
            if (formula.classList.contains("math-block")) displayChanged = true;
            const previous = reusable.get(formulaNodeKey(formula))?.shift();
            if (previous) formula.replaceWith(previous);
            else typeset(formula);
        }
        suffix.append(block);
    }
    for (const block of oldSuffix) block.remove();
    message.append(suffix);
    if (displayChanged) {
        displayBlocks = Array.from(message.querySelectorAll(".math-block .katex-display > .katex"),
            math => ({ block: math.closest(".math-block"), math }));
        measuredWidth = 0;
    }
    renderedBlocks = nextMarkup;
    renderedMarkdown = markdown;
}

window.warmLamiMathFonts = () => {
    if (fontsWarmed) return;
    fontsWarmed = true;
    for (const font of ["16px KaTeX_Main", "italic 16px KaTeX_Math", "16px KaTeX_Size1", "16px KaTeX_Size2"]) {
        document.fonts.load(font).catch(() => {});
    }
};

window.renderLamiMath = ([revision, markdown, color, link, fontSize], initialFragment) => {
    page = revision;
    reportedHeight = 0;
    if (fontSize !== renderedFontSize) {
        renderedFontSize = fontSize;
        document.body.style.fontSize = fontSize + "px";
        measuredWidth = 0;
    }
    document.body.style.color = color;
    document.body.style.setProperty("--link", link);
    if (initialFragment || markdown !== renderedMarkdown) {
        replaceMarkdown(markdown, initialFragment);
    } else {
        resetInteractions();
    }
    if (fontsWarmed && revision === 1 && document.fonts.status === "loaded") measureLayout();
    scheduleLayout();
};

function resetInteractions() {
    window.getSelection()?.removeAllRanges();
    for (const { block } of displayBlocks) block.scrollLeft = 0;
}

window.resumeLamiMath = (revision) => {
    page = revision;
    reportedHeight = 0;
    resetInteractions();
    scheduleLayout();
};

new ResizeObserver(scheduleLayout).observe(message);
document.fonts.addEventListener("loadingdone", () => {
    measuredWidth = 0;
    scheduleLayout();
});
const initial = document.getElementById("lami-first-page");
if (initial) {
    const { color, link, size } = initial.dataset;
    window.renderLamiMath([1, null, color, link, Number(size)], initial.content);
    initial.remove();
}
window.LamiMath.ready(page);
