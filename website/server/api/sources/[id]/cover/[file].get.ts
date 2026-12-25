import { readCover } from '../../../../lib/library'

export default defineEventHandler(event => {
  const image = readCover(getRouterParam(event, 'id')!, getRouterParam(event, 'file')!)
  setHeader(event, 'Content-Type', 'image/jpeg')
  return image
})
