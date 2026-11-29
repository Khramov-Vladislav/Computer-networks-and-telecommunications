#!/bin/zsh

if (( $# < 1 || $# > 2 )); then
  printf 'Запуск: zsh %s ФАЙЛ_ЗАХВАТА [URL]\n' "$0" >&2
  exit 2
fi

capture=${1:a}
case "$capture" in
  *.pcap|*.pcapng) ;;
  *) printf 'Укажите файл захвата .pcap или .pcapng.\n' >&2; exit 2 ;;
esac

if [[ ! -f $capture ]]; then
  printf 'Сначала запустите захват. Файл ещё не создан: %s\n' "$capture" >&2
  exit 1
fi

log_path=${capture%.*}-commands.txt
browser_url=${2:-https://pingwebsite.com}

if ! (setopt NO_CLOBBER; : > "$log_path") 2>/dev/null; then
  printf 'Не удалось создать новый журнал: %s\n' "$log_path" >&2
  exit 1
fi

log_command() {
  local command_exit
  printf '\n[%s] ' "$(date '+%Y-%m-%d %H:%M:%S %z')"
  printf '%q ' "$@"
  printf '\n'
  "$@"
  command_exit=$?
  printf '[Код завершения: %d]\n' "$command_exit"
}

{
  printf 'Файл захвата: %s\n' "$capture"
  printf 'Журнал: %s\n' "$log_path"
  log_command ping -n -c 4 -t 12 masspinger.org
  log_command traceroute -n -m 30 -w 2 uptrends.com
  log_command open "$browser_url"
} 2>&1 | tee -a "$log_path"
