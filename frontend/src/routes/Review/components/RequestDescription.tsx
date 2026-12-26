import { ReactNode } from "react";
import ReactMarkdown from "react-markdown";
import { CodeProps } from "react-markdown/lib/ast-to-react";
import remarkGfm from "remark-gfm";
import { markdownComponents } from "../../../components/Markdown";

const descriptionComponents = {
  ...markdownComponents,
  p: ({ children }: { children: ReactNode }) => (
    <p className="my-2 whitespace-pre-wrap first:mt-0 last:mb-0">{children}</p>
  ),
  blockquote: ({ children }: { children: ReactNode }) => (
    <blockquote className="my-2 border-l-2 border-slate-300 pl-3 italic text-slate-600 dark:border-slate-700 dark:text-slate-400">
      {children}
    </blockquote>
  ),
  code: ({ inline, children }: CodeProps) =>
    inline ? (
      <code className="rounded bg-slate-100 px-1 py-0.5 font-mono text-xs text-slate-800 dark:bg-slate-900 dark:text-slate-200">
        {children}
      </code>
    ) : (
      <code className="font-mono text-xs">{children}</code>
    ),
  pre: ({ children }: { children: ReactNode }) => (
    <pre className="my-2 overflow-x-auto rounded border border-slate-200 bg-slate-100 p-2 text-slate-800 dark:border-slate-700 dark:bg-slate-900 dark:text-slate-200">
      {children}
    </pre>
  ),
  table: ({ children }: { children: ReactNode }) => (
    <div className="my-2 overflow-x-auto">
      <table className="border-collapse text-sm">{children}</table>
    </div>
  ),
  th: ({ children }: { children: ReactNode }) => (
    <th className="border border-slate-300 bg-slate-100 px-2 py-1 text-left font-medium dark:border-slate-700 dark:bg-slate-900">
      {children}
    </th>
  ),
  td: ({ children }: { children: ReactNode }) => (
    <td className="border border-slate-300 px-2 py-1 dark:border-slate-700">
      {children}
    </td>
  ),
};

function RequestDescription({ description }: { description?: string }) {
  if (!description?.trim()) {
    return null;
  }

  return (
    <div className="max-w-prose break-words pb-6 text-slate-600 dark:text-slate-300">
      <ReactMarkdown
        remarkPlugins={[remarkGfm]}
        components={descriptionComponents}
      >
        {description}
      </ReactMarkdown>
    </div>
  );
}

export default RequestDescription;
