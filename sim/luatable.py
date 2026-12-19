"""Reads the plain-text Lua tables the stock 360 app keeps (calibinfo.lua, lens.lua, sensor.lua).

Only what those files use: nested { } tables, name = value, ["name"] = value,
numbers (also written as a / b), quoted strings, true/false, and -- comments.
"""
import re

_TOKEN = re.compile(r'''
    \s+ | --[^\n]* |
    (?P<num>-?\d+\.?\d*(?:[eE][-+]?\d+)?) |
    (?P<str>"[^"]*") |
    (?P<name>[A-Za-z_][A-Za-z_0-9]*) |
    (?P<sym>[{}=,\[\]/*])
''', re.X)


def _tokens(text):
    pos = 0
    while pos < len(text):
        m = _TOKEN.match(text, pos)
        if not m:
            raise ValueError(f'cannot read Lua text at {pos}: {text[pos:pos + 30]!r}')
        pos = m.end()
        if m.lastgroup:
            yield m.lastgroup, m.group(m.lastgroup)


class _Reader:
    def __init__(self, text):
        self.toks = list(_tokens(text))
        self.i = 0

    def peek(self, ahead=0):
        j = self.i + ahead
        return self.toks[j] if j < len(self.toks) else (None, None)

    def take(self):
        t = self.toks[self.i]
        self.i += 1
        return t

    def value(self):
        kind, val = self.take()
        if kind == 'num':
            num = float(val)
            while self.peek() in (('sym', '/'), ('sym', '*')):     # a few lens rows are written as a / b
                op = self.take()[1]
                other = float(self.take()[1])
                num = num / other if op == '/' else num * other
            return num
        if kind == 'str':
            return val[1:-1]
        if kind == 'name':
            if val in ('true', 'false'):
                return val == 'true'
            return val
        if (kind, val) == ('sym', '{'):
            return self.table()
        raise ValueError(f'unexpected {val!r}')

    def table(self):
        items, named = [], {}
        while True:
            kind, val = self.peek()
            if (kind, val) == ('sym', '}'):
                self.take()
                break
            if (kind, val) == ('sym', ','):
                self.take()
                continue
            if (kind, val) == ('sym', '['):          # ["key"] = value
                self.take()
                key = self.value()
                self.take()                           # ]
                self.take()                           # =
                named[key] = self.value()
            elif kind == 'name' and self.peek(1) == ('sym', '='):
                self.take()
                self.take()
                named[val] = self.value()
            else:
                items.append(self.value())
        if named and items:
            named['_list'] = items
            return named
        return named if named else items


def load(path):
    """Returns {global name: value} for a file of `Name = {...}` statements."""
    with open(path, encoding='utf-8', errors='replace') as f:
        r = _Reader(f.read())
    out = {}
    while r.peek()[0] is not None:
        kind, name = r.take()
        if kind != 'name' or r.take() != ('sym', '='):
            raise ValueError(f'expected "Name =" near {name!r}')
        out[name] = r.value()
    return out
