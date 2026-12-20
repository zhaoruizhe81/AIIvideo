import {
  AbsoluteFill,
  Composition,
  Img,
  Interactive,
  Sequence,
  staticFile,
  Track,
  useVideoConfig,
} from "remotion";
import { Audio } from "@remotion/media";
import {
  center,
  Device,
  ease,
  Glint,
  gold,
  Grain,
  ink,
  Mark,
  Mountains,
  pos,
  range,
  Rays,
  turn,
  useTime,
} from "./Optics";

const night =
  "radial-gradient(ellipse at 75% 80%, #423021, #171619 45%, #08090b 90%)";
const paper = "radial-gradient(ellipse at 70% 35%,#fffefa,#f6f3ec 60%,#e5dfd5)";

const Words = ({
  x,
  y,
  t,
  first,
  second,
  small,
  dark = false,
  size = 124,
}: {
  x: number;
  y: number;
  t: number;
  first: string;
  second: string;
  small: string;
  dark?: boolean;
  size?: number;
}) => (
  <div
    style={{
      ...pos(x, y),
      color: dark ? ink : "#fffaf3",
      whiteSpace: "nowrap",
    }}
  >
    {[first, second, small].map((line, i) => {
      const p = ease(t, 0.13 * i, 0.13 * i + 0.81);
      return (
        <div
          key={line}
          style={{
            overflow: "hidden",
            paddingBottom: 7,
            marginTop: i === 2 ? 34 : 0,
          }}
        >
          <div
            style={{
              fontWeight: i === 2 ? 450 : 650,
              fontSize: i === 2 ? 43 : size,
              letterSpacing: i === 2 ? 1 : -5,
              lineHeight: 1.13,
              opacity: p * (i === 2 ? 0.77 : 1),
              transform: `translateY(${(1 - p) * 108}%)`,
            }}
          >
            {line}
          </div>
        </div>
      );
    })}
  </div>
);

const Brand = ({ end = false }) => {
  const t = useTime(),
    p = ease(t, end ? 0 : 0.53, end ? 0.81 : 1.69),
    word = ease(t, end ? 0.28 : 1.29, end ? 1.15 : 2.17);
  const x = 960 - 355 * word,
    y = 540 - (end ? 110 : 0) * word;
  const fade = 1 - turn(t, 3.42, 4);
  return (
    <AbsoluteFill
      style={{
        background:
          "radial-gradient(ellipse at 52% 105%,#442b14 0%,#141215 43%,#06070a 85%)",
      }}
    >
      <Rays strength={0.42 * ease(t, 0.05, 1)} shift={end ? 4 : 0} />
      <AbsoluteFill
        style={{
          opacity: end ? 1 : fade,
          transform: `scale(${1 + (1 - fade) * 0.16})`,
        }}
      >
        <div
          style={{
            ...pos(x - 110, y - 95),
            transform: `scale(${(1.5 - 0.5 * word) * (1 + 0.4 * (1 - p))}) rotateY(${(1 - p) * 80}deg)`,
          }}
        >
          <Mark size={220} light={range(t, 0.5, 3) * 2.3 - 0.35} p={p} />
        </div>
        <div
          style={{
            ...pos(752, y - 124),
            height: 248,
            lineHeight: "248px",
            fontFamily: "Helvetica Neue,Arial",
            fontWeight: 800,
            fontSize: 187,
            letterSpacing: -6,
            opacity: word,
            clipPath: `inset(0 ${(1 - word) * 100}% 0 0)`,
            transform: `translateX(${(word - 1) * 60}px)`,
          }}
        >
          AIIvideo
        </div>
        {end ? (
          <>
            <Interactive.Div
              name="片尾主张"
              style={{
                ...pos(0, 589),
                width: 1920,
                textAlign: "center",
                fontSize: 60,
                fontWeight: 500,
                letterSpacing: 5,
                opacity: ease(t, 0.62, 1.44),
                translate: `0 ${(1 - ease(t, 0.62, 1.44)) * 32}px`,
              }}
            >
              片源自己选，进度留在本机。
            </Interactive.Div>
            <Interactive.Div
              name="项目地址"
              style={{
                ...pos(0, 836),
                width: 1920,
                textAlign: "center",
                fontFamily: "Helvetica Neue,Arial",
                fontSize: 41,
                letterSpacing: 1,
                color: "#ffe1a6",
                opacity: ease(t, 1, 1.75),
              }}
            >
              github.com/zhaoruizhe81/AIIvideo
            </Interactive.Div>
          </>
        ) : null}
      </AbsoluteFill>
      <Glint
        x={-130 + 2240 * turn(t, 0, 1.49)}
        y={540}
        width={2300}
        opacity={1 - range(t, 1.1, 1.5)}
      />
      {!end ? <Glint x={960} y={540} width={3400} opacity={1 - fade} /> : null}
    </AbsoluteFill>
  );
};

const Reveal = () => {
  const t = useTime(),
    arrive = ease(t, 0, 1.65),
    q = turn(t, 2.84, 4.23),
    exit = turn(t, 5.52, 6);
  return (
    <AbsoluteFill style={{ background: night }}>
      <Rays strength={0.8} shift={3} />
      <div style={{ ...pos(0, 0), transform: `translateX(${-860 * q}px)` }}>
        <Words
          x={150}
          y={335}
          t={t - 0.15}
          first="把影院"
          second="装进口袋"
          small="AIIvideo 开源安卓播放器"
          size={137}
        />
      </div>
      <AbsoluteFill style={{ transform: `translateY(${-1250 * exit}px)` }}>
        <Device
          image="history"
          x={2270 - 718 * q}
          y={1040 - 505 * q}
          w={400}
          rz={8 * q}
          ry={-21}
          shine={0.12 + t * 0.12}
        />
        <Device
          image="episodes"
          x={1510 - 562 * q}
          y={1550 - 978 * arrive - 32 * q}
          w={410 + 42 * q}
          rz={13 - 13 * q}
          ry={-25 + 23 * q}
          shine={t * 0.13}
        />
        <Device
          image="featured"
          x={1135 + 150 * (1 - arrive) - 750 * q}
          y={1480 - 930 * arrive + 3 * q}
          w={436 - 26 * q}
          rz={-8 + 2 * arrive - 2 * q}
          rx={8 - 8 * arrive}
          ry={-32 + 24 * arrive + 32 * q}
          shine={0.1 + t * 0.14}
        />
      </AbsoluteFill>
      <Glint x={960} y={540} width={3400} opacity={1 - range(t, 0, 0.34)} />
    </AbsoluteFill>
  );
};

const Transfer = () => {
  const t = useTime(),
    p = ease(t, 0, 0.97),
    q = turn(t, 3.87, 4.76),
    e = turn(t, 5.51, 6);
  const scan = Math.sin(t * 3.2) * 229;
  return (
    <AbsoluteFill style={{ background: paper, color: ink }}>
      <div style={{ ...pos(0, 0), transform: `translateX(${-q * 1120}px)` }}>
        <Words
          x={154}
          y={329}
          t={t}
          first="你的片源"
          second="自己选"
          dark
          small="扫码、文件或链接导入"
          size={130}
        />
      </div>
      <div
        style={{
          ...pos(1342 - 732 * q, 550 + (1 - p) * 300),
          transform: `scale(${0.67 + 0.33 * p - 0.26 * q})`,
          opacity: p,
        }}
      >
        {[0, 1, 2, 3, 4].map((i) => (
          <div
            key={i}
            style={{
              ...pos(-360 - i * 68, -360 - i * 68),
              width: 720 + i * 136,
              height: 720 + i * 136,
              borderRadius: "50%",
              border: "1px solid #bda97e",
              opacity: 0.37 - i * 0.064,
              transform: `scale(${0.95 + Math.sin(t * 2 - i * 0.32) * 0.06})`,
            }}
          />
        ))}
        <div
          style={{
            ...pos(-287, -287),
            width: 574,
            height: 574,
            background: "white",
            borderRadius: 42,
            boxShadow: "0 42px 94px #5a3e112b,0 3px 4px #7457200c",
            ...center,
          }}
        >
          <Img
            src={staticFile(`qr${Math.floor(t / 0.65) % 6}.png`)}
            style={{ width: 496, height: 496, imageRendering: "pixelated" }}
          />
          <div
            style={{
              ...pos(20, 287 + scan),
              width: 534,
              height: 4,
              borderRadius: 4,
              background: "#ffb400",
              boxShadow: "0 0 22px 5px #ffc118aa",
              opacity: 0.65 * (1 - q),
            }}
          />
        </div>
        {Array.from({ length: 54 }, (_, i) => {
          const a = i * 2.4 + t * 0.1,
            r = (340 + (i % 9) * 22) * (1 + 0.2 * Math.cos(i + t)),
            s = 3 + (i % 8) * 1.3;
          return (
            <div
              key={i}
              style={{
                ...pos(r * Math.cos(a), r * Math.sin(a)),
                background: i % 4 ? "#be8821" : "#121214",
                opacity: 0.56,
                width: s,
                height: s,
                transform: `rotate(${i * 32 + t * 30}deg)`,
              }}
            />
          );
        })}
      </div>
      <Device
        image="import"
        x={2340 - 1100 * q}
        y={599 - 52 * q}
        w={446}
        ry={-24 + 18 * q}
        rz={11 - 8 * q}
        shine={q * 0.74}
      />
      <div
        style={{
          ...pos(0, 0),
          width: 1920,
          height: 1080,
          background: ink,
          clipPath: `inset(${50 * (1 - e)}% 0)`,
        }}
      />
    </AbsoluteFill>
  );
};

const Resume = () => {
  const t = useTime(),
    q = turn(t, 1.48, 2.57),
    exit = turn(t, 5.47, 6),
    x = 960 + 393 * q,
    y = 510 - 120 * q;
  const clock = Math.round(270 * ease(t, 0, 1.08));
  const numbers = [Math.floor(clock / 60), clock % 60]
    .map((n) => String(n).padStart(2, "0"))
    .join(":");
  return (
    <AbsoluteFill style={{ background: night }}>
      <Rays strength={q * 0.53} shift={2} />
      <div
        style={{
          ...pos(x - 700, y - 209),
          width: 1400,
          height: 418,
          ...center,
          fontFamily: "Helvetica Neue,Arial",
          whiteSpace: "nowrap",
          fontVariantNumeric: "tabular-nums",
          fontWeight: 600,
          fontSize: 352 - 149 * q,
          letterSpacing: 0,
          color: gold,
          opacity: 1 - exit,
          transform: `translateY(${-100 * exit}px)`,
        }}
      >
        {numbers}
      </div>
      <div
        style={{
          ...pos(x - (1280 - 644 * q) / 2, y + 225 - 103 * q),
          width: 1280 - 644 * q,
          height: 6,
          background: "#ffffff36",
          borderRadius: 6,
          opacity: 1 - exit,
        }}
      >
        <div
          style={{
            position: "relative",
            background: gold,
            height: 6,
            width: `${(clock / 1440) * 100}%`,
            borderRadius: 6,
          }}
        >
          <div
            style={{
              position: "absolute",
              right: -12,
              top: -10,
              width: 26,
              height: 26,
              borderRadius: 99,
              background: gold,
              boxShadow: "0 0 36px 5px #ffb64288",
            }}
          />
        </div>
      </div>
      <div
        style={{
          ...pos(1008, 594 + 45 * (1 - q)),
          width: 690,
          textAlign: "center",
          opacity: range(q, 0.55, 1) * (1 - exit),
        }}
      >
        <Interactive.Div
          name="续播"
          style={{ fontSize: 89, fontWeight: 600, letterSpacing: -3 }}
        >
          从这里，接着看
        </Interactive.Div>
        <Interactive.Div
          name="进度"
          style={{ fontSize: 40, color: "#d8d5cc", marginTop: 28 }}
        >
          每一集，单独记进度
        </Interactive.Div>
      </div>
      <Device
        image="episodes"
        x={-610 + 1110 * q - 320 * exit}
        y={740 - 195 * q + 1100 * exit}
        w={396 + 9 * t}
        ry={34 - 19 * q}
        rz={-15 + 10 * q}
        shine={0.18 * t}
      />
    </AbsoluteFill>
  );
};

const Cinema = () => {
  const t = useTime(),
    p = ease(t, 0, 0.78),
    q = turn(t, 1.65, 2.75),
    full = turn(t, 3.38, 4.51);
  const w = 459 + 206 * q + 474 * full,
    h = w * 2.12;
  const panel = 1920 / 1080,
    innerWidth = w * 0.95 * (1 - q) + (h - 0.05 * w) * q;
  const boxH = innerWidth / panel,
    alpha = 1 - range(t, 2.85, 3.55);
  const x = 545 + 415 * q;
  return (
    <AbsoluteFill style={{ background: "#0a0b0f" }}>
      <AbsoluteFill style={{ opacity: 0.32 + full * 0.68 }}>
        <Mountains t={t} />
      </AbsoluteFill>
      <AbsoluteFill style={{ background: "#07080bd6", opacity: 1 - full }} />
      <div
        style={{
          ...pos(0, 0),
          opacity: 1 - range(q, 0, 0.47),
          transform: `translateX(${q * 740}px)`,
        }}
      >
        <Words
          x={948}
          y={329}
          t={t + 0.12}
          first="转过来"
          second="看得更尽兴"
          small="横竖屏，自在切换"
          size={121}
        />
      </div>
      <Device
        x={x}
        y={540 + 600 * (1 - p)}
        w={w}
        ratio={2.12}
        rz={-90 * q}
        ry={(1 - p) * 24}
        shine={0.1 + q * 0.9}
      >
        <div
          style={{
            ...pos((w * 0.95 - innerWidth) / 2, (h - 0.05 * w - boxH) / 2),
            width: innerWidth,
            height: boxH,
            transform: `rotate(${90 * q}deg)`,
            overflow: "hidden",
          }}
        >
          <Mountains t={t} />
        </div>
        <div
          style={{
            ...pos(0, 0),
            width: w * 0.95,
            height: h - 0.05 * w,
            transform: `rotate(${90 * q}deg)`,
            opacity: alpha * Math.abs(q - 0.5) * 2,
          }}
        >
          <div
            style={{
              ...pos(
                (w * 0.95 - innerWidth) / 2 + 40,
                (h - 0.05 * w) / 2 +
                  ((h - 0.05 * w) * (1 - q) + w * 0.95 * q) / 2 -
                  140,
              ),
              width: innerWidth - 80,
            }}
          >
            <div style={{ height: 5, background: "#ffffff89" }}>
              <div
                style={{
                  width: `${26 + 6 * t}%`,
                  height: 5,
                  background: gold,
                  position: "relative",
                }}
              >
                <div
                  style={{
                    position: "absolute",
                    right: -8,
                    top: -6,
                    background: "#fff",
                    borderRadius: 99,
                    width: 17,
                    height: 17,
                  }}
                />
              </div>
            </div>
            <div style={{ ...center, marginTop: 22, gap: 25, fontSize: 38 }}>
              <span>‹‹</span>
              <div
                style={{
                  ...center,
                  background: gold,
                  borderRadius: 99,
                  width: 58,
                  height: 58,
                  gap: 5,
                }}
              >
                <div style={{ background: ink, width: 6, height: 23 }} />
                <div style={{ background: ink, width: 6, height: 23 }} />
              </div>
              <span>››</span>
            </div>
          </div>
        </div>
      </Device>
    </AbsoluteFill>
  );
};

const Local = () => {
  const t = useTime(),
    p = ease(t, 0, 1.08),
    q = turn(t, 3.4, 4);
  return (
    <AbsoluteFill style={{ background: paper }}>
      <div style={{ ...pos(0, 0), opacity: 1 - q }}>
        <Words
          x={145}
          y={335}
          t={t}
          first="你的片单"
          second="留在本机"
          dark
          small="喜欢、收藏、进度，无需登录"
          size={128}
        />
      </div>
      <Device
        image="preferences"
        x={1620 + 150 * (1 - p)}
        y={765 - 365 * p - 40 * t - 1100 * q}
        w={493}
        ratio={1043 / 600}
        rz={12}
        ry={-17}
        shine={p * 0.7}
      />
      <Device
        image="history"
        x={1190 - 40 * (1 - p)}
        y={1370 - 750 * p + 24 * t + 1340 * q}
        w={554}
        rz={9}
        ry={-16}
        shine={0.12 + t * 0.16}
      />
      <AbsoluteFill style={{ background: "#08090b", opacity: q }} />
    </AbsoluteFill>
  );
};

const Film = () => {
  const { fps } = useVideoConfig();
  return (
    <AbsoluteFill
      style={{
        background: "#090a0c",
        color: "#fff",
        fontFamily: '"PingFang SC", "Hiragino Sans GB", sans-serif',
        overflow: "hidden",
      }}
    >
      <Track name="镜头">
        <Sequence name="聚光" durationInFrames={4 * fps}>
          <Brand />
        </Sequence>
        <Sequence name="掌心影院" from={4 * fps} durationInFrames={6 * fps}>
          <Reveal />
        </Sequence>
        <Sequence name="片源" from={10 * fps} durationInFrames={6 * fps}>
          <Transfer />
        </Sequence>
        <Sequence name="续播" from={16 * fps} durationInFrames={6 * fps}>
          <Resume />
        </Sequence>
        <Sequence name="日出" from={22 * fps} durationInFrames={6 * fps}>
          <Cinema />
        </Sequence>
        <Sequence name="本机片单" from={28 * fps} durationInFrames={4 * fps}>
          <Local />
        </Sequence>
        <Sequence name="落版" from={32 * fps} durationInFrames={4 * fps}>
          <Brand end />
        </Sequence>
      </Track>
      <Grain />
      <Audio src={staticFile("master.wav")} />
    </AbsoluteFill>
  );
};

export const MyComposition = () => (
  <Composition
    id="AIIvideo"
    component={Film}
    width={1920}
    height={1080}
    fps={60}
    durationInFrames={2160}
  />
);
