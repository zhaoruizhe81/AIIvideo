import { AbsoluteFill } from "remotion";
import { Device, Grain, Mark, Rays, pos } from "./Optics";

export const Poster = ({ vertical = false }) => (
  <AbsoluteFill
    style={{
      background:
        "radial-gradient(ellipse at 73% 90%, #794320, #211c19 43%, #090a0e 87%)",
      color: "white",
      fontFamily: "PingFang SC,sans-serif",
      overflow: "hidden",
    }}
  >
    <div
      style={{
        ...pos(vertical ? -520 : 0, vertical ? 570 : 0),
        width: 1920,
        height: 1080,
        transform: vertical ? "scale(1.5) rotate(-23deg)" : "scale(1.15)",
      }}
    >
      <Rays strength={0.96} shift={3.6} />
    </div>
    <div
      style={{
        ...pos(vertical ? 0 : 136, vertical ? 148 : 302),
        width: vertical ? 1080 : 745,
        textAlign: vertical ? "center" : "left",
      }}
    >
      <div
        style={{
          display: "flex",
          justifyContent: vertical ? "center" : "flex-start",
          alignItems: "center",
          gap: 16,
          marginBottom: vertical ? 43 : 35,
        }}
      >
        <Mark size={vertical ? 106 : 90} light={1.6} />
        <div
          style={{
            fontSize: vertical ? 98 : 83,
            fontWeight: 800,
            fontFamily: "Helvetica Neue,Arial",
            letterSpacing: -3,
          }}
        >
          AIIvideo
        </div>
      </div>
      <div
        style={{
          lineHeight: 1.14,
          fontWeight: 650,
          letterSpacing: -5,
          fontSize: vertical ? 116 : 148,
        }}
      >
        {vertical ? (
          "把影院装进口袋"
        ) : (
          <>
            把影院
            <br />
            装进口袋
          </>
        )}
      </div>
      <div
        style={{
          color: "#ffd784",
          fontSize: vertical ? 44 : 41,
          marginTop: 36,
          letterSpacing: 1,
        }}
      >
        片源自己选，进度留在本机。
      </div>
    </div>
    {vertical ? (
      <>
        <Device image="history" x={960} y={1268} w={468} rz={15} ry={-18} />
        <Device image="episodes" x={141} y={1230} w={473} rz={-13} ry={15} />
        <Device image="featured" x={533} y={1249} w={628} rz={-2} ry={-6} />
      </>
    ) : (
      <>
        <Device image="episodes" x={1531} y={533} w={412} rz={11} ry={-21} />
        <Device image="featured" x={1122} y={541} w={450} rz={-7} ry={-10} />
      </>
    )}
    <Grain />
  </AbsoluteFill>
);
