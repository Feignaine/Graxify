(function () {
  const storageKey = "graxify-language";
  let language = "en";
  try {
    language = localStorage.getItem(storageKey) === "id" ? "id" : "en";
  } catch (e) {
    console.warn("Could not read the saved language preference.", e);
  }

  function applyLanguage(next) {
    language = next === "id" ? "id" : "en";
    document.documentElement.lang = language;

    document.querySelectorAll("[data-en][data-id]").forEach(function (element) {
      element.textContent = element.getAttribute("data-" + language);
    });
    document.querySelectorAll("[data-en-content][data-id-content]").forEach(function (element) {
      element.setAttribute("content", element.getAttribute("data-" + language + "-content"));
    });
    document.querySelectorAll("[data-en-aria][data-id-aria]").forEach(function (element) {
      element.setAttribute("aria-label", element.getAttribute("data-" + language + "-aria"));
    });
    document.querySelectorAll("[data-en-placeholder][data-id-placeholder]").forEach(function (element) {
      element.setAttribute("placeholder", element.getAttribute("data-" + language + "-placeholder"));
    });
    document.querySelectorAll("[data-en-title][data-id-title]").forEach(function (element) {
      element.setAttribute("title", element.getAttribute("data-" + language + "-title"));
    });
    document.querySelectorAll("[data-language]").forEach(function (button) {
      button.setAttribute("aria-pressed", String(button.dataset.language === language));
    });

    try {
      localStorage.setItem(storageKey, language);
    } catch (e) {
      console.warn("Could not save the language preference.", e);
    }
    window.dispatchEvent(new CustomEvent("graxify-language-change", { detail: { language: language } }));
  }

  document.querySelectorAll("[data-language]").forEach(function (button) {
    button.addEventListener("click", function () {
      applyLanguage(button.dataset.language);
    });
  });
  window.GraxifyLanguage = {
    get current() { return language; },
    set: applyLanguage
  };
  applyLanguage(language);
})();
