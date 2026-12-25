import { HighlightStyle, StreamLanguage, syntaxHighlighting } from '@codemirror/language';
import { tags as t } from '@lezer/highlight';

const KEYWORDS = new Set(['nil', 'true', 'false', 'if', 'elsif', 'else', 'return', 'let', 'in', 'fn', 'lambda', 'end']);

export const aviatorLanguage = StreamLanguage.define({
  token(stream) {
    if (stream.eatSpace()) return null;

    // Single or double quoted string
    const ch = stream.peek();
    if (ch === "'" || ch === '"') {
      const quote = stream.next();
      let escaped = false;
      while (!stream.eol()) {
        const next = stream.next();
        if (escaped) {
          escaped = false;
        } else if (next === '\\') {
          escaped = true;
        } else if (next === quote) {
          break;
        }
      }
      return 'string';
    }

    // Regex literal /.../
    if (ch === '/' && stream.match(/^\/(?:\\.|[^/\\])+\//)) {
      return 'regexp';
    }

    // Number
    if (stream.match(/^\d+(?:\.\d+)?(?:[eE][+-]?\d+)?[MN]?/)) {
      return 'number';
    }

    // Multi-char operators
    if (stream.match(/^(?:==|!=|>=|<=|&&|\|\||=~|\?\:)/)) {
      return 'operator';
    }

    // Single-char operators
    if (stream.match(/^[=<>!+\-*/%&|^~?:]/)) {
      return 'operator';
    }

    // Brackets & punctuation
    if (stream.match(/^[()[\]{},.]/)) {
      return 'punctuation';
    }

    // $ctx / $tgt / $explode special variables
    if (stream.match(/^\$[A-Za-z_][A-Za-z0-9_]*/)) {
      return 'specialVar';
    }

    // Identifier / keyword / function call
    if (stream.match(/^[A-Za-z_][A-Za-z0-9_]*/)) {
      const word = stream.current();
      if (KEYWORDS.has(word)) {
        return 'keyword';
      }
      // Lookahead for '(' -> function name
      if (stream.match(/^\s*(?=\()/, false)) {
        return 'function';
      }
      return 'variableName';
    }

    stream.next();
    return null;
  },
  tokenTable: {
    specialVar: t.special(t.variableName),
    function: t.function(t.variableName),
  },
});

export const geistHighlightStyle = HighlightStyle.define([
  { tag: t.keyword, color: '#6d28d9', fontWeight: '600' },
  { tag: t.string, color: '#047857' },
  { tag: t.regexp, color: '#b45309' },
  { tag: t.number, color: '#1d4ed8' },
  { tag: t.function(t.variableName), color: '#2563eb', fontWeight: '500' },
  { tag: t.special(t.variableName), color: '#b45309', fontWeight: '600' },
  { tag: t.operator, color: '#52525b', fontWeight: '500' },
  { tag: t.punctuation, color: '#71717a' },
  { tag: t.variableName, color: '#09090b' },
]);

export const aviatorHighlightExtensions = [aviatorLanguage, syntaxHighlighting(geistHighlightStyle)];
