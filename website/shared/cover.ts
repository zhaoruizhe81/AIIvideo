export const coverWidth = 1440
export const coverHeight = 720
export const maxCoverBytes = 1024 * 1024

export function defaultArtwork(category: string) {
  return /动[漫画]|番剧/.test(category) ? 'rail' : /自然|纪录/.test(category) ? 'forest' : 'dawn'
}
