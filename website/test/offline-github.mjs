// 在正式构建的服务进程中模拟 GitHub 超时，不触碰真实发布服务。
const original = globalThis.fetch
globalThis.fetch = (input, init) => {
  const url = new URL(input instanceof Request ? input.url : input, 'http://localhost')
  if (url.hostname === 'api.github.com') {
    return Promise.reject(new DOMException('模拟 GitHub 超时', 'TimeoutError'))
  }
  return original(input, init)
}
