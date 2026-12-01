/** Text formats readable both in the browser and by the backend. */
export const TEXT_FILE_EXTENSIONS = [
  'txt',
  'md',
  'markdown',
  'csv',
  'tsv',
  'log',
  'json',
  'xml',
  'html',
  'htm',
  'yml',
  'yaml',
] as const;

/** PDF and Office documents are parsed by the backend. */
export const DOCUMENT_ACCEPT_TYPES = [...TEXT_FILE_EXTENSIONS, 'pdf', 'docx', 'doc', 'xlsx', 'xls']
  .map((extension) => `.${extension}`)
  .join(',');

const textExtensions = new Set<string>(TEXT_FILE_EXTENSIONS);

export function isTextDocument(file: Pick<File, 'name'>): boolean {
  const dot = file.name.lastIndexOf('.');
  return dot >= 0 && textExtensions.has(file.name.slice(dot + 1).toLowerCase());
}
