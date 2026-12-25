import { getSource, siteUrl } from '../../../lib/library'

export default defineEventHandler(event => {
  const item = getSource(getRouterParam(event, 'id')!)
  return { ...item, siteUrl: siteUrl(item.id) }
})
