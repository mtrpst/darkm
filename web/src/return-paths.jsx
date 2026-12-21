import React, { useLayoutEffect, useRef, useState } from "react";

// Draw configured return paths above the steps they connect.
export function ReturnPaths({ steps = [], children }) {
  const container = useRef(null);
  const [lines, setLines] = useState([]);
  const routes = steps.filter(step => step.return_to).map(step => ({ from: step.name, to: step.return_to }));
  const key = JSON.stringify(routes);
  useLayoutEffect(() => {
    const root = container.current;
    if (!root || !routes.length) { setLines([]); return; }
    function measure() {
      const bounds = root.getBoundingClientRect();
      const nodes = [...root.querySelectorAll("[data-return-step]")];
      setLines(routes.flatMap((route, index) => {
        const from = nodes.find(node => node.dataset.returnStep === route.from);
        const to = nodes.find(node => node.dataset.returnStep === route.to);
        if (!from || !to) return [];
        const a = from.getBoundingClientRect();
        const b = to.getBoundingClientRect();
        return [{ ...route, x1: a.left + a.width / 2 - bounds.left, x2: b.left + b.width / 2 - bounds.left, y: 12 + index * 18 }];
      }));
    }
    measure();
    const observer = typeof ResizeObserver === "undefined" ? null : new ResizeObserver(measure);
    observer?.observe(root);
    return () => observer?.disconnect();
  }, [key]);
  const height = routes.length ? 28 + (routes.length - 1) * 18 : 0;
  return <div ref={container} className="return-paths" style={{ paddingTop: height }}>
    {routes.map(route => <span className="sr-only" key={`${route.from}-${route.to}`}>Return from {route.from} to {route.to}</span>)}
    {lines.length > 0 && <svg className="return-paths-lines" aria-hidden="true">
      {lines.map(line => <g key={`${line.from}-${line.to}`}>
        <path d={`M ${line.x1} ${height} V ${line.y} H ${line.x2} V ${height - 5} m -4 -4 l 4 4 l 4 -4`} />
        <text x={(line.x1 + line.x2) / 2} y={line.y - 2} textAnchor="middle">return</text>
      </g>)}
    </svg>}
    {children}
  </div>;
}
