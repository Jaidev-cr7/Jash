# Jash

Jash is a small Unix-like shell written in Java. It provides an interactive command-line interface, shell builtins, external command execution, pipelines, redirection, background jobs, history, variables, and programmable completion in a compact implementation.

## Features

- Interactive command-line interface with a `$` prompt, powered by JLine 3.
- Builtin and external command execution.
- External executable lookup through `PATH` and process execution with `ProcessBuilder`.
- Directory navigation with `cd`, including relative paths, absolute paths, and `~` expansion.
- Command and executable completion with tab completion.
- Filename and path completion relative to the current directory.
- Partial completion using the longest common prefix of matching commands or files.
- Multiple-match completion that lists candidates after a repeated tab press.
- Programmable completion with `complete -C`; completion commands receive the command name, current word, and previous word, along with `COMP_LINE` and `COMP_POINT`.
- Quoting and escaping with single quotes, double quotes, and backslashes.
- Output and error redirection with `>`, `1>`, `2>`, `>>`, `1>>`, and `2>>`.
- Multi-command pipelines with `|`, including builtin commands inside pipelines.
- Background commands and pipelines with a trailing `&`.
- Job listing with `jobs` and completion notifications before the next prompt.
- In-session command history with JLine navigation and the `history` builtin.
- History expansion with `!!` and `!N`.
- History file loading, writing, appending, and persistence through `HISTFILE`.
- Shell variables declared with `declare` and expanded with `$VAR` or `${VAR}` outside single quotes.
- Canonical path resolution and executable validation for command lookup.

## Builtins

- `echo` - Print its arguments.
- `exit` - Save configured history and exit the shell.
- `type` - Report whether a command is a builtin or show the executable found on `PATH`.
- `pwd` - Print the current working directory.
- `cd` - Change the current working directory.
- `declare` - Create, update, and display shell variables.
- `jobs` - List tracked background jobs and their status.
- `history` - Display, clear, read, write, or append command history.
- `complete` - Register, remove, and display programmable completion specifications.

## Usage

### Requirements

- JDK 21 or newer.
- Maven 3.9 or newer.
- A Unix-like environment with external commands available on `PATH`.

JLine 3.26.3 is declared in `pom.xml` and is downloaded automatically by Maven. JAR files do not need to be committed to the repository.

On Ubuntu or Debian, install the prerequisites with:

```bash
sudo apt update
sudo apt install openjdk-21-jdk maven
```

### Build and run

From the project root:

```bash
mvn clean compile
mvn exec:java
```

Exit with:

```text
exit
```

### Shell examples

```text
$ pwd
/path/to/Java-shell
$ echo hello
hello
$ cd /tmp
$ type echo
echo is a shell builtin
$ echo hello | wc -c
6
$ sleep 5 &
[1] 12345
$ jobs
[1]+  Running                sleep 5 &
$ history
```

Variables and expansion:

```text
$ declare NAME=Jash
$ echo $NAME
Jash
$ echo "Hello ${NAME}"
Hello Jash
```

Redirection and append redirection:

```text
$ echo first > output.txt
$ echo second >> output.txt
$ cat output.txt
first
second
$ command-that-does-not-exist 2> errors.txt
```

History persistence can be enabled with `HISTFILE`:

```bash
HISTFILE="$PWD/.jash_history" mvn exec:java
```

History commands include `history N`, `history -c`, `history -r FILE`, `history -w FILE`, and `history -a FILE`. Previous commands can also be recalled with `!!` and `!N`.

### Completion

Builtin names, executables on `PATH`, and filenames can be completed with Tab. A partial match is extended to its common prefix; repeated Tab lists multiple candidates. Programmable completion can be registered as follows:

```text
$ complete -C my-completer my-command
$ my-command <Tab>
```

The configured completion program is invoked with the command name, current word, and previous word as positional arguments. Jash also provides `COMP_LINE` and `COMP_POINT` in its environment.

## Project Structure

```text
.
├── Main.java
├── pom.xml
├── README.md
└── .gitignore
```

`Main.java` contains the shell implementation. `pom.xml` declares the JLine dependency and Maven build/run plugins.

## Limitations

- Jash is not a full Bash or POSIX shell implementation.
- The parser supports the implemented quoting, escaping, expansion, redirection, pipeline, and background forms but does not implement the complete shell grammar.
- Job control is simplified: jobs are tracked by Java processes or threads, without full terminal ownership, signals, suspension, or foreground job control.
- Pipelines collect each command's output in memory and run commands sequentially rather than using streaming operating-system pipes.
- Programmable completion supports one registered command per target name and passes a limited completion context; it does not implement the full Bash completion system.
- Parameter expansion is limited to variables created with `declare`; environment-variable expansion and advanced shell expansions are not implemented.
- Advanced shell features such as command substitution, glob expansion, functions, scripting constructs, shell operators beyond those implemented, signal handling, and the broader set of Bash builtin options are absent.
