import {
  AbsoluteFill,
  Img,
  Sequence,
  staticFile,
  Track,
  useVideoConfig,
} from "remotion";
import { Audio } from "@remotion/media";
import {
  Device,
  Glint,
  gold,
  Grain,
  ink,
  Mark,
  Mountains,
  pos,
  Rays,
  turn,
  useTime,
  ease,
  range,
} from "./Optics";

const paper = "radial-gradient(ellipse at 40% 30%,#fffffd,#f6f3ec 55%,#e5dfd5)";
const dark = "radial-gradient(ellipse at 88% 65%,#472e16,#181518 49%,#07080b)";

const Caption = ({
  a,
  b,
  light = false,
  y = 206,
}: {
  a: string;
  b: string;
  light?: boolean;
  y?: number;
}) => {
  const t = useTime();
  return (
    <div
      style={{
        ...pos(0, y),
        width: 1080,
        textAlign: "center",
        color: light ? ink : "white",
      }}
    >
      {[a, b].map((line, i) => (
        <div key={line} style={{ overflow: "hidden" }}>
          <div
            style={{
              fontSize: i ? 45 : 103,
              fontWeight: i ? 450 : 650,
              letterSpacing: i ? 0 : -4,
              paddingBlock: 8,
              opacity: i ? 0.78 : 1,
              translate: `0 ${(1 - ease(t, i * 0.17, 0.77 + i * 0.17)) * 108}%`,
            }}
          >
            {line}
          </div>
        </div>
      ))}
    </div>
  );
};

const Wave = () => (
  <div
    style={{
      ...pos(0, 0),
      width: 1920,
      height: 1080,
      transform: "translate(-420px,400px) rotate(-16deg) scale(1.35)",
    }}
  >
    <Rays strength={0.77} />
  </div>
);

const Logo = ({ end = false }) => {
  const t = useTime(),
    p = ease(t, 0.08, 0.93),
    q = ease(t, 0.41, 1.35),
    z = end ? 0 : turn(t, 3.4, 4);
  return (
    <AbsoluteFill style={{ background: dark }}>
      <Wave />
      <div
        style={{
          ...pos(0, 585),
          width: 1080,
          textAlign: "center",
          transform: `scale(${1 + 0.3 * z})`,
          opacity: 1 - z,
        }}
      >
        <Mark size={296} p={p} light={0.5 * t} />
        <div
          style={{
            fontFamily: "Helvetica Neue,Arial",
            fontSize: 183,
            fontWeight: 800,
            letterSpacing: -6,
            opacity: q,
            translate: `0 ${(1 - q) * 67}px`,
          }}
        >
          AIIvideo
        </div>
        <div
          style={{
            fontSize: 47,
            fontWeight: 500,
            marginTop: 46,
            letterSpacing: 2,
            opacity: ease(t, 0.85, 1.47),
          }}
        >
          {end ? "片源自己选，进度留在本机。" : "开源安卓播放器"}
        </div>
      </div>
      {end ? (
        <div
          style={{
            ...pos(0, 1438),
            width: 1080,
            textAlign: "center",
            fontSize: 38,
            color: "#ffdb91",
            opacity: ease(t, 1.1, 1.76),
          }}
        >
          github.com/zhaoruizhe81/AIIvideo
        </div>
      ) : null}
      <Glint
        x={-120 + 1320 * turn(t, 0, 1.1)}
        y={775}
        opacity={1 - range(t, 0.7, 1.1)}
      />
    </AbsoluteFill>
  );
};

const Shelf = ({ local = false }) => {
  const t = useTime(),
    p = ease(t, 0, 1.3),
    progress = local ? ease(t, 0, 4) : turn(t, 2.6, 3.88),
    exit = turn(t, local ? 3.48 : 5.45, local ? 4 : 6);
  return (
    <AbsoluteFill style={{ background: local ? paper : dark }}>
      {local ? null : <Wave />}
      <AbsoluteFill style={{ translate: `0 ${-1750 * exit}px` }}>
        <Caption
          a={local ? "片单留在本机" : "把影院装进口袋"}
          b={local ? "喜欢、收藏、进度，无需登录" : "从首页直接回到上次那一集"}
          light={local}
        />
        {local ? (
          <>
            <Device
              image="preferences"
              x={880 - 65 * progress}
              y={1830 - 873 * p}
              ratio={1043 / 600}
              w={536}
              rz={11}
              ry={-15}
            />
            <Device
              image="history"
              x={371 + 48 * progress}
              y={2110 - 795 * p}
              w={694}
              rz={-7 + 4 * progress}
              ry={14}
              shine={t * 0.21}
            />
          </>
        ) : (
          <>
            <Device
              image="history"
              x={1420 - 375 * progress}
              y={1350 - 132 * p}
              w={449}
              rz={12}
              ry={-20}
            />
            <Device
              image="featured"
              x={540 - 562 * progress}
              y={2070 - 965 * p + 97 * progress}
              w={563 - 115 * progress}
              rz={-12 + 15 * p - 18 * progress}
              ry={-36 + 34 * p + 22 * progress}
              shine={t * 0.21}
            />
            <Device
              image="episodes"
              x={1520 - 980 * progress}
              y={1094}
              w={566}
              rz={13 - 13 * progress}
              ry={-24 + 24 * progress}
              shine={t * 0.13}
            />
          </>
        )}
      </AbsoluteFill>
    </AbsoluteFill>
  );
};

const QR = () => {
  const t = useTime(),
    p = ease(t, 0, 0.84),
    q = turn(t, 3.84, 4.89),
    out = turn(t, 5.56, 6);
  return (
    <AbsoluteFill style={{ background: paper }}>
      <Caption a="片源自己选" b="扫码、文件或链接导入" light />
      <div
        style={{
          ...pos(540 - 1080 * q, 1050),
          transform: `scale(${0.76 + 0.24 * p})`,
          opacity: p,
        }}
      >
        {[0, 1, 2, 3, 4].map((i) => (
          <div
            key={i}
            style={{
              ...pos(-457 - i * 57, -457 - i * 57),
              width: 914 + i * 114,
              height: 914 + i * 114,
              borderRadius: "50%",
              border: "2px solid #b19358",
              opacity: 0.31 - i * 0.066,
              transform: `scale(${0.95 + Math.sin(t * 2 - i * 0.32) * 0.055})`,
            }}
          />
        ))}
        <div
          style={{
            ...pos(-355, -355),
            padding: 45,
            background: "#fff",
            borderRadius: 49,
            boxShadow: "0 43px 110px #532a1028",
          }}
        >
          <Img
            src={staticFile(`qr${Math.floor(t / 0.65) % 6}.png`)}
            style={{
              display: "block",
              width: 620,
              height: 620,
              imageRendering: "pixelated",
            }}
          />
        </div>
        <div
          style={{
            ...pos(-326, Math.sin(t * 3) * 290),
            width: 652,
            height: 4,
            background: "#ffbd19",
            boxShadow: "0 0 25px #ffa200",
            opacity: 0.64,
          }}
        />
      </div>
      <Device
        image="import"
        x={1590 - 1050 * q}
        y={1090}
        w={556}
        ry={-19 + 19 * q}
        rz={14 - 14 * q}
      />
      <AbsoluteFill
        style={{ background: ink, clipPath: `inset(${50 * (1 - out)}% 0)` }}
      />
    </AbsoluteFill>
  );
};

const Timecode = () => {
  const t = useTime(),
    p = turn(t, 1.51, 2.48),
    s = Math.round(270 * ease(t, 0, 1.08)),
    end = turn(t, 5.5, 6);
  return (
    <AbsoluteFill style={{ background: dark }}>
      <Wave />
      <div
        style={{
          ...pos(0, 734 - 568 * p - 635 * end),
          width: 1080,
          textAlign: "center",
        }}
      >
        <div
          style={{
            fontFamily: "Helvetica Neue",
            color: gold,
            fontVariantNumeric: "tabular-nums",
            fontWeight: 600,
            fontSize: 300 - p * 126,
          }}
        >
          0{Math.floor(s / 60)}:{String(s % 60).padStart(2, "0")}
        </div>
        <div
          style={{
            margin: "25px auto 34px",
            width: 834 - 237 * p,
            height: 6,
            background: "#ffffff30",
          }}
        >
          <div
            style={{
              width: `${(s / 1440) * 100}%`,
              position: "relative",
              height: 6,
              background: gold,
            }}
          >
            <div
              style={{
                position: "absolute",
                right: -12,
                top: -9,
                background: gold,
                width: 24,
                height: 24,
                borderRadius: 24,
              }}
            />
          </div>
        </div>
        <div style={{ fontSize: 78, fontWeight: 600, opacity: p }}>
          从这里，接着看
        </div>
      </div>
      <Device
        image="episodes"
        x={540}
        y={2840 - 1410 * p + 1360 * end}
        w={714 + 14 * t}
        rx={8 * p}
        rz={-12 + 12 * p}
        shine={t * 0.14}
      />
    </AbsoluteFill>
  );
};

const Vista = () => {
  const t = useTime(),
    r = turn(t, 1.55, 2.64),
    q = turn(t, 3.18, 4.77),
    w = 552 - 112 * r + 1610 * q,
    h = w * 2.1;
  const width = w * 0.95 * (1 - r) + (h - w * 0.05) * r,
    height = (width * 9) / 16;
  return (
    <AbsoluteFill style={{ background: "#090a0d" }}>
      <div style={{ ...pos(0, 0), opacity: 1 - range(q, 0, 0.44) }}>
        <Caption a="转过来，看尽兴" b="横竖屏，自在切换" />
      </div>
      <Device
        x={540 - 360 * q}
        y={1720 - 638 * ease(t, 0, 0.7) - 122 * q}
        w={w}
        rz={-90 * r}
        ratio={2.1}
      >
        <div
          style={{
            ...pos((w * 0.95 - width) / 2, (h - w * 0.05 - height) / 2),
            width,
            height,
            transform: `rotate(${90 * r}deg)`,
            overflow: "hidden",
          }}
        >
          <Mountains t={t} />
        </div>
      </Device>
    </AbsoluteFill>
  );
};

const Vertical = () => {
  const { fps } = useVideoConfig();
  return (
    <AbsoluteFill
      style={{
        background: "#08090b",
        overflow: "hidden",
        fontFamily: '"PingFang SC",sans-serif',
        color: "white",
      }}
    >
      <Track name="竖版镜头">
        <Sequence name="标志" durationInFrames={4 * fps}>
          <Logo />
        </Sequence>
        <Sequence name="首页" from={4 * fps} durationInFrames={6 * fps}>
          <Shelf />
        </Sequence>
        <Sequence name="扫码" from={10 * fps} durationInFrames={6 * fps}>
          <QR />
        </Sequence>
        <Sequence name="续播" from={16 * fps} durationInFrames={6 * fps}>
          <Timecode />
        </Sequence>
        <Sequence name="转屏" from={22 * fps} durationInFrames={6 * fps}>
          <Vista />
        </Sequence>
        <Sequence name="我的" from={28 * fps} durationInFrames={4 * fps}>
          <Shelf local />
        </Sequence>
        <Sequence name="落版" from={32 * fps} durationInFrames={4 * fps}>
          <Logo end />
        </Sequence>
      </Track>
      <Grain />
      <Audio src={staticFile("master.wav")} />
    </AbsoluteFill>
  );
};
export default Vertical;
