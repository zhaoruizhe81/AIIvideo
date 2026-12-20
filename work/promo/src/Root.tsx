import { MyComposition } from "./Composition";
import { Composition, Still } from "remotion";
import { Poster } from "./Poster";
import Vertical from "./Portrait";

export const RemotionRoot: React.FC = () => {
  return (
    <>
      <MyComposition />
      <Still
        id="Cover"
        component={Poster}
        width={1920}
        height={1080}
        defaultProps={{ vertical: false }}
      />
      <Still
        id="CoverPortrait"
        component={Poster}
        width={1080}
        height={1920}
        defaultProps={{ vertical: true }}
      />
      <Composition
        id="Portrait"
        component={Vertical}
        width={1080}
        height={1920}
        durationInFrames={2160}
        fps={60}
      />
    </>
  );
};
