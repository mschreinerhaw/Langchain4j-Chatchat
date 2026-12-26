import { h } from 'vue';
import { reportParts } from '../utils/reportNumbers.js';

export function ReportValue({ value }) {
  return reportParts(value ?? '—', (text, css) => h('span', { class: css }, text));
}
