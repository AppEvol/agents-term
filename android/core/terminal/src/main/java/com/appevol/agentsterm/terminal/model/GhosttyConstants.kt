package com.appevol.agentsterm.terminal.model

/** Ghostty physical key constants matching `ghostty/vt/key/event.h`. */
object GhosttyKey {
    const val UNIDENTIFIED = 0
    const val BACKQUOTE = 1
    const val BACKSLASH = 2
    const val BRACKET_LEFT = 3
    const val BRACKET_RIGHT = 4
    const val COMMA = 5
    const val DIGIT_0 = 6
    const val DIGIT_1 = 7
    const val DIGIT_2 = 8
    const val DIGIT_3 = 9
    const val DIGIT_4 = 10
    const val DIGIT_5 = 11
    const val DIGIT_6 = 12
    const val DIGIT_7 = 13
    const val DIGIT_8 = 14
    const val DIGIT_9 = 15
    const val EQUAL = 16
    const val A = 20
    const val B = 21
    const val C = 22
    const val D = 23
    const val E = 24
    const val F = 25
    const val G = 26
    const val H = 27
    const val I = 28
    const val J = 29
    const val K = 30
    const val L = 31
    const val M = 32
    const val N = 33
    const val O = 34
    const val P = 35
    const val Q = 36
    const val R = 37
    const val S = 38
    const val T = 39
    const val U = 40
    const val V = 41
    const val W = 42
    const val X = 43
    const val Y = 44
    const val Z = 45
    const val MINUS = 46
    const val PERIOD = 47
    const val QUOTE = 48
    const val SEMICOLON = 49
    const val SLASH = 50
    const val BACKSPACE = 53
    const val ENTER = 58
    const val SPACE = 63
    const val TAB = 64
    const val DELETE = 68
    const val END = 69
    const val HOME = 71
    const val INSERT = 72
    const val PAGE_DOWN = 73
    const val PAGE_UP = 74
    const val ARROW_DOWN = 75
    const val ARROW_LEFT = 76
    const val ARROW_RIGHT = 77
    const val ARROW_UP = 78
    const val ESCAPE = 120

    /** Maps an ASCII character to its physical [GhosttyKey] for Ctrl/Alt chord encoding. */
    fun fromAsciiChar(ch: Char): Int =
        when (ch.lowercaseChar()) {
            in 'a'..'z' -> A + (ch.lowercaseChar() - 'a')
            in '0'..'9' -> DIGIT_0 + (ch - '0')
            '!' -> DIGIT_1
            '@' -> DIGIT_2
            '#' -> DIGIT_3
            '$' -> DIGIT_4
            '%' -> DIGIT_5
            '^' -> DIGIT_6
            '&' -> DIGIT_7
            '*' -> DIGIT_8
            '(' -> DIGIT_9
            ')' -> DIGIT_0
            '`',
            '~' -> BACKQUOTE
            '\\',
            '|' -> BACKSLASH
            '[',
            '{' -> BRACKET_LEFT
            ']',
            '}' -> BRACKET_RIGHT
            ',',
            '<' -> COMMA
            '=',
            '+' -> EQUAL
            '-',
            '_' -> MINUS
            '.',
            '>' -> PERIOD
            '\'',
            '"' -> QUOTE
            ';',
            ':' -> SEMICOLON
            '/',
            '?' -> SLASH
            ' ' -> SPACE
            '\t' -> TAB
            '\n',
            '\r' -> ENTER
            else -> UNIDENTIFIED
        }
}

/** Ghostty modifier bitmask matching `ghostty/vt/key/event.h`. */
object GhosttyMods {
    const val NONE = 0
    const val SHIFT = 1 shl 0
    const val CTRL = 1 shl 1
    const val ALT = 1 shl 2
    const val SUPER = 1 shl 3
}

/** Ghostty key action matching `ghostty/vt/key/event.h`. */
object GhosttyKeyAction {
    const val RELEASE = 0
    const val PRESS = 1
    const val REPEAT = 2
}

/** Ghostty style flag masks matching `ghostty/vt/style.h`. */
object GhosttyStyleFlags {
    const val BOLD = 1 shl 0
    const val ITALIC = 1 shl 1
    const val FAINT = 1 shl 2
    const val BLINK = 1 shl 3
    const val INVERSE = 1 shl 4
    const val INVISIBLE = 1 shl 5
    const val STRIKETHROUGH = 1 shl 6
    const val OVERLINE = 1 shl 7
    const val UNDERLINE_SHIFT = 8
    const val UNDERLINE_MASK = 0x7 shl UNDERLINE_SHIFT

    fun underlineStyle(flags: Int): Int = (flags and UNDERLINE_MASK) ushr UNDERLINE_SHIFT
}

/** Ghostty cursor visual styles matching `ghostty/vt/types.h`. */
object GhosttyCursorStyle {
    const val BAR = 0
    const val BLOCK = 1
    const val UNDERLINE = 2
    const val BLOCK_HOLLOW = 3
}

/** Ghostty cell width tags matching `ghostty/vt/screen.h`. */
object GhosttyCellWide {
    const val NARROW = 0
    const val WIDE = 1
    const val SPACER_TAIL = 2
    const val SPACER_HEAD = 3
}
