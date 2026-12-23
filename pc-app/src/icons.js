// The line icons, drawn by us on a 24 x 24 grid. The TV app uses the same paths.
export const ICONS = {
  controller: 'M7 7.5h10a4.75 4.75 0 0 1 0 9.5c-1.5 0-2.2-1-3-2.2h-4c-.8 1.2-1.5 2.2-3 2.2a4.75 4.75 0 0 1 0-9.5z M7.2 10v3.2 M5.6 11.6h3.2',
  keyboard: 'M4.5 6.5h15a2 2 0 0 1 2 2v7a2 2 0 0 1-2 2h-15a2 2 0 0 1-2-2v-7a2 2 0 0 1 2-2z M6.5 10h.01 M10.2 10h.01 M13.8 10h.01 M17.5 10h.01 M8 14h8',
  drive: 'M5 7h14a2 2 0 0 1 2 2v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V9a2 2 0 0 1 2-2z M6.5 14h3 M16.8 12h.01',
  serial: 'M9 3v5 M15 3v5 M6.5 8h11v3a5.5 5.5 0 0 1-11 0z M12 16.5V21',
  other: 'M12 4v13.5 M10 6l2-3 2 3z M12 14.5l-4.5-3V9 M12 12.5l4.5-3V8 M7.5 8h.01 M16.5 7h.01 M12 17.6a1.7 1.7 0 1 0 .01 0z',
};

const SVG = 'http://www.w3.org/2000/svg';

export function icon(name) {
  const svg = document.createElementNS(SVG, 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('aria-hidden', 'true');
  const path = document.createElementNS(SVG, 'path');
  path.setAttribute('d', ICONS[name] ?? ICONS.other);
  svg.append(path);
  return svg;
}
