import { randomUUID } from 'node:crypto'
import { createWriteStream } from 'node:fs'
import { mkdir, rm } from 'node:fs/promises'
import type { IncomingMessage } from 'node:http'
import { homedir } from 'node:os'
import { join } from 'node:path'
import { Transform } from 'node:stream'
import { pipeline } from 'node:stream/promises'

export const MAX_UPLOAD_BYTES = 200 * 1024 * 1024

/** Keeps the name readable but never lets it leave the upload folder. */
export function safeFileName(name: string): string {
  const base = name.split(/[\\/]/).pop() ?? ''
  const clean = base.replace(/[\u0000-\u001f\u007f`]/g, '').trim().slice(-120)
  return clean === '' || clean === '.' || clean === '..' ? 'fisier' : clean
}

/** Streams the request body to ~/uploads/<id>/<name> and returns that path. */
export async function saveUpload(
  req: IncomingMessage,
  name: string,
  root = join(homedir(), 'uploads'),
  maxBytes = MAX_UPLOAD_BYTES,
): Promise<string> {
  const dir = join(root, randomUUID().slice(0, 8))
  const path = join(dir, safeFileName(name))
  await mkdir(dir, { recursive: true })
  let size = 0
  const limiter = new Transform({
    transform(chunk: Buffer, _encoding, done) {
      size += chunk.length
      if (size > maxBytes) done(new Error('Fișierul este prea mare'))
      else done(null, chunk)
    },
  })
  try {
    await pipeline(req, limiter, createWriteStream(path))
  } catch (error) {
    await rm(dir, { recursive: true, force: true })
    throw error
  }
  return path
}
