export interface SourceVersion {
  id: string
  name: string
  version: string
  author: string
  spiderId: string
  hosts: string[]
  sha256: string
  size: number
  createdAt: string
}

export interface SourceItem {
  id: string
  name: string
  description: string
  category: string
  publishedVersionId: string | null
  versions: SourceVersion[]
}
