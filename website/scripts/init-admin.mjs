import { randomBytes } from 'node:crypto'
import { writeFileSync } from 'node:fs'

const password = randomBytes(24).toString('base64url')
writeFileSync('.env', `AII_ADMIN_PASSWORD=${password}\nAII_PUBLIC_URL=\n`, { flag: 'wx', mode: 0o600 })
console.log('随机管理密码已写入 website/.env。请保密，已有文件不会被覆盖。')
