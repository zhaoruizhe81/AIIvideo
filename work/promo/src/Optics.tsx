import React from "react";
import {
  AbsoluteFill,
  Easing,
  Img,
  interpolate,
  random,
  staticFile,
  useCurrentFrame,
  useVideoConfig,
} from "remotion";

export const useTime = () => useCurrentFrame() / useVideoConfig().fps;
export const range = (t: number, a: number, b: number) =>
  interpolate(t, [a, b], [0, 1], {
    extrapolateLeft: "clamp",
    extrapolateRight: "clamp",
  });
export const ease = (t: number, a: number, b: number) =>
  Easing.bezier(0.19, 0.87, 0.23, 1)(range(t, a, b));
export const turn = (t: number, a: number, b: number) =>
  Easing.bezier(0.77, 0, 0.19, 1)(range(t, a, b));
export const gold = "#ffca52",
  ink = "#121316";
export const pos = (x: number, y: number): React.CSSProperties => ({
  position: "absolute",
  left: x,
  top: y,
});
export const center: React.CSSProperties = {
  display: "flex",
  justifyContent: "center",
  alignItems: "center",
};

// 与应用顶栏相同的三角负形，灯光扫过两片独立切面。
export const Mark = ({ size = 140, p = 1, light = 0.5, dark = false }) => (
  <svg
    width={size}
    height={(size * 26) / 30}
    viewBox="0 0 30 26"
    style={{ overflow: "visible" }}
  >
    <defs>
      <linearGradient id="gold" x1={light - 1} x2={light + 0.4} y1="0" y2=".4">
        <stop stopColor="#e8941e" />
        <stop offset="0.42" stopColor="#ffd66b" />
        <stop offset="0.55" stopColor="#fff4d2" />
        <stop offset="0.72" stopColor="#ffca45" />
        <stop offset="1" stopColor="#ef9f21" />
      </linearGradient>
    </defs>
    <path
      fillRule="evenodd"
      d="M1 22 10 4q1-2 3 0l9 18H1Z M9 11l7 4-7 4Z"
      fill="url(#gold)"
      transform={`translate(${(p - 1) * 9} ${(1 - p) * 15})`}
      opacity={p}
    />
    <path
      d="m19 5 8 16"
      stroke={dark ? ink : "#fbfaf6"}
      strokeWidth="3.5"
      strokeLinecap="round"
      strokeDasharray="18"
      strokeDashoffset={18 * (1 - p)}
    />
  </svg>
);

export const Rays = ({ strength = 1, shift = 0 }) => {
  const t = useTime() + shift;
  return (
    <AbsoluteFill style={{ overflow: "hidden", opacity: strength }}>
      <svg viewBox="0 0 1920 1080" width="1920" height="1080">
        <defs>
          <linearGradient id="ray">
            <stop stopColor="#ffa133" stopOpacity=".09" />
            <stop offset=".32" stopColor="#fab24c" />
            <stop offset=".52" stopColor="#fff4bf" />
            <stop offset=".8" stopColor="#d89243" />
            <stop offset="1" stopColor="#fac486" stopOpacity=".25" />
          </linearGradient>
        </defs>
        {Array.from({ length: 126 }, (_, i) => {
          const u = i / 125,
            w = Math.sin(t * 0.68 + u * 3),
            a = 500 + 240 * Math.sin(u * 2.8 + t * 0.4),
            b = 780 + w * 125;
          return (
            <path
              key={i}
              d={`M-60 ${100 + u * 980} C${a} ${1440 - u * 440} ${980 + w * 230} ${b} 2000 ${-20 + u * 450 + 160 * w}`}
              stroke="url(#ray)"
              fill="none"
              opacity={
                0.04 + 0.17 * u ** 3 + 0.12 * Math.pow(Math.cos(u * 6 + t), 12)
              }
              strokeWidth={i % 23 === 0 ? 2 : 1}
            />
          );
        })}
        {Array.from({ length: 135 }, (_, i) => (
          <circle
            key={i}
            cx={
              ((random(i) * 2000 + t * (8 + random(i + 230) * 26)) % 2000) - 40
            }
            cy={
              1100 -
              ((random(i + 321) * 1160 + t * (random(i) * 26 + 9)) % 1160)
            }
            r={0.5 + 1.7 * random(i + 30) ** 4}
            fill="#ffda93"
            opacity={0.26 + 0.23 * Math.sin(t * 1.8 + i)}
          />
        ))}
      </svg>
    </AbsoluteFill>
  );
};

export const Glint = ({
  x,
  y,
  opacity = 1,
  width = 1150,
}: {
  x: number;
  y: number;
  opacity?: number;
  width?: number;
}) => (
  <div
    style={{
      ...pos(x - width / 2, y - 145),
      height: 290,
      width,
      opacity,
      background:
        "radial-gradient(ellipse 50% 1% at center,#fff9d6 0%,#ffad48aa 20%,transparent 95%),radial-gradient(ellipse 22% 35%,#f69c314a,transparent),radial-gradient(ellipse 5% 6%,#fff8d1 1%,#ffd05077 24%,transparent 100%)",
      mixBlendMode: "screen",
    }}
  />
);

type DeviceProps = {
  image?: string;
  x: number;
  y: number;
  w: number;
  rz?: number;
  rx?: number;
  ry?: number;
  ratio?: number;
  children?: React.ReactNode;
  shine?: number;
};
export const Device = ({
  image,
  x,
  y,
  w,
  rz = 0,
  rx = 0,
  ry = 0,
  ratio = 1246 / 600,
  children,
  shine = 0.45,
}: DeviceProps) => {
  const h = w * ratio,
    r = Math.min(w, h) * 0.121,
    bezel = Math.min(w, h) * 0.025;
  return (
    <div
      style={{
        ...pos(x - w / 2, y - h / 2),
        width: w,
        height: h,
        transform: `perspective(3100px) rotateZ(${rz}deg) rotateY(${ry}deg) rotateX(${rx}deg)`,
        transformStyle: "preserve-3d",
      }}
    >
      {[-16, -12, -8, -4, 0].map((z, i) => (
        <div
          key={z}
          style={{
            position: "absolute",
            inset: -1,
            borderRadius: r,
            transform: `translateZ(${z}px)`,
            background: `linear-gradient(${107 + i}deg,#151618 0%,#dad7cf 6%,#45433f 9%,#191917 32%,#777 46%,#fff6df 52%,#79756e 55%,#34332f 78%,#dfd8c7 93%,#292824)`,
            boxShadow:
              i === 0 ? "0 45px 90px #0007,0 12px 22px #0004" : undefined,
          }}
        />
      ))}
      <div
        style={{
          position: "absolute",
          inset: 2,
          borderRadius: r - 3,
          background: "#08090a",
          boxShadow: "inset 0 0 0 2px #ffffff24",
          transform: "translateZ(1px)",
        }}
      />
      <div
        style={{
          position: "absolute",
          inset: bezel,
          overflow: "hidden",
          borderRadius: r - bezel,
          background: "black",
          transform: "translateZ(2px)",
        }}
      >
        {image ? (
          <Img
            src={staticFile(image + ".jpg")}
            style={{
              width: "100%",
              height: "100%",
              objectFit: "cover",
              objectPosition: "center top",
            }}
          />
        ) : null}
        {children}
        <AbsoluteFill
          style={{
            background: `linear-gradient(117deg, transparent ${shine * 100 - 56}%,#fffffa13 ${shine * 100 - 10}%,#ffffff06 ${shine * 100}%,transparent ${shine * 100 + 1}%)`,
          }}
        />
      </div>
    </div>
  );
};

export const Grain = () => {
  const f = useCurrentFrame();
  return (
    <AbsoluteFill
      style={{
        pointerEvents: "none",
        opacity: 0.052,
        mixBlendMode: "overlay",
        overflow: "hidden",
      }}
    >
      <Img
        src={staticFile("grain.png")}
        style={{
          ...pos(-(f % 5) * 59, -(f % 7) * 43),
          width: 2180,
          height: 1390,
          imageRendering: "pixelated",
        }}
      />
    </AbsoluteFill>
  );
};

export const Mountains = ({ t }: { t: number }) => (
  <AbsoluteFill style={{ overflow: "hidden", background: "#191926" }}>
    {["dawn.jpg", "hills0.png", "hills1.png", "hills2.png", "hills3.png"].map(
      (name, i) => (
        <Img
          key={name}
          src={staticFile(name)}
          style={{
            width: "100%",
            height: "100%",
            position: "absolute",
            transform: `translateX(${(3 - t) * i * i * 0.12}%) scale(${1.08 + 0.012 * i * t})`,
            transformOrigin: "64% 45%",
          }}
        />
      ),
    )}
    <svg
      viewBox="0 0 1920 1080"
      style={{ width: "100%", height: "100%", position: "absolute" }}
    >
      {Array.from({ length: 11 }, (_, i) => {
        const phase = Math.sin(t * (5 + random(i) * 4) + i),
          dx = Math.cos(t * 0.61 + i) * 24;
        return (
          <path
            key={i}
            d={`M-23 ${phase * 9 - 3} Q-6 -6 0 3 Q7 -6 23 ${phase * 8 - 4} Q9 -4 0 6 Q-8 -4 -23 ${phase * 9 - 3}`}
            fill="#261a17"
            opacity={0.62 + random(i) * 0.33}
            transform={`translate(${530 + t * 157 - i * 53 + dx} ${390 + Math.sin(t + i) * 9 + (i % 2 === 0 ? i * 12 : -i * 9) - 18 * t}) scale(${0.21 + random(i) * 0.43})`}
          />
        );
      })}
    </svg>
  </AbsoluteFill>
);
