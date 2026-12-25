import { publicUrl } from '../lib/auth'

export default defineEventHandler(() => ({ url: publicUrl() ? `${publicUrl()}/api/market.json` : '' }))
