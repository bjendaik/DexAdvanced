'use strict';

const dexEnglish = document.documentElement.lang === 'en';
const dexText = (vietnamese, english) => dexEnglish ? english : vietnamese;

if (dexEnglish) {
  for (const element of document.querySelectorAll('[data-en]')) {
    element.textContent = element.dataset.en;
  }
  for (const element of document.querySelectorAll('[data-en-label]')) {
    element.setAttribute('aria-label', element.dataset.enLabel);
  }
}
