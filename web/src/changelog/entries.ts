// The changelog is a build-time artifact: entries are authored here (newest first) and bundled
// into the SPA, so it can only change with a deploy — never at runtime. The newest entry's
// version must equal APP_VERSION in ./version.ts (the shell's eager import — this file stays
// out of the main bundle): a release adds the entry AND bumps that literal; entries.test.ts
// pins the pair. Bodies are markdown, one per language (content, not chrome — hence not in
// locales/); keep the phrases tests assert on in plain text runs, and follow the Polish style
// conventions (inclusive slash forms, active voice).
interface ChangelogEntry {
  version: string;
  /** Release date, YYYY-MM-DD. Keep the array strictly descending by date. */
  date: string;
  /** Markdown body, English. */
  en: string;
  /** Markdown body, Polish. */
  pl: string;
}

export const CHANGELOG: readonly ChangelogEntry[] = [
  {
    version: "0.37.0",
    date: "2027-01-01",
    en: `- **Arrange the graph your way.** Drag a schema or a table and it stays where you put it, also after you reload the page or open it in another browser. Everybody has their own arrangement, so yours changes nothing for others. What a later import adds appears beside it. **Back to automatic layout** forgets your positions, after asking.
- **Also without a mouse.** Select a box and move it with the arrow keys, or with the **Move** buttons in its panel.
- **Save your filters under a name.** On the pages **Tables**, **Columns**, **Graph**, **Lineage** and **Suggestions** you can keep the filters you use often and open them again with two clicks. Only you see them, unless you share them with everyone. Nobody else can change what you shared.
- **Mail is better protected.** If somebody changes the sender or the public address directly in the database, Hypatia stops sending mail until an administrator saves the settings again. Links in mail can no longer be redirected that way.
- **Large Toadie catalogs are read faster.** When you approve a reading that brings back thousands of references, it now ends in seconds. Before, it could run out of time and fail.
- **Deleting a database also deletes the decisions about results made from it.** Until now they stayed behind, where nobody could see them. A result that stays in the catalog gets a line in its history.

**Good to know**
- Around one table or column the graph is always laid out automatically, so nothing can be moved there, and columns have no positions of their own yet.
- You can keep up to 50 saved filters on each page.
- The guide to backups now has ready commands for restoring one, on Kubernetes and with Docker Compose.

**Before you update**
- Take a backup of the database first, as always. This update adds two tables and deletes the decisions whose source database left the catalog earlier.
- **If Hypatia sends mail, save the mail settings once after the update.** An administrator opens **Settings**, then **Outgoing mail**, checks the values, enters the password again if the mail server needs one, and saves. Until then no mail is sent: nobody can reset a password, and people who sign in with a code from an e-mail cannot sign in.
- Make sure first that one administrator can sign in without such a code.
- Reload the Hypatia pages you have open after the update.`,
    pl: `- **Ułóż graf po swojemu.** Przeciągnij schemat lub tabelę, a zostaną tam, gdzie je położysz, także po odświeżeniu strony i w innej przeglądarce. Każdy ma własny układ, więc Twój niczego nie zmienia u innych. To, co doda późniejszy import, pojawia się obok. Przycisk **Wróć do układu automatycznego** usuwa Twoje pozycje, ale najpierw o to pyta.
- **Także bez myszy.** Wybierz węzeł i przesuń go strzałkami albo przyciskami **Przesuń** w jego panelu.
- **Zapisz filtry pod nazwą.** Na stronach **Tabele**, **Kolumny**, **Graf**, **Pochodzenie** i **Propozycje** możesz zachować często używane filtry i otworzyć je dwoma kliknięciami. Widzisz je tylko Ty, chyba że udostępnisz je wszystkim. Tego, co udostępnisz, nikt inny nie zmieni.
- **Poczta jest lepiej chroniona.** Jeśli ktoś zmieni nadawcę lub adres publiczny bezpośrednio w bazie danych, Hypatia przestaje wysyłać pocztę, dopóki administrator/ka nie zapisze ustawień ponownie. W ten sposób nie da się już podmienić linków w wiadomościach.
- **Duże katalogi z Toadie wczytują się szybciej.** Gdy zatwierdzisz odczyt, który przywraca tysiące odwołań, kończy się on w kilka sekund. Wcześniej mógł przekroczyć limit czasu i się nie udać.
- **Usunięcie bazy danych usuwa też decyzje o wynikach, które z niej powstały.** Dotąd zostawały w miejscu, w którym nikt ich nie widział. Wynik, który zostaje w katalogu, dostaje wpis w historii.

**Warto wiedzieć**
- Wokół jednej tabeli lub kolumny graf zawsze układa się automatycznie, więc niczego nie da się tam przesunąć, a kolumny nie mają jeszcze własnych pozycji.
- Na każdej stronie możesz mieć do 50 zapisanych filtrów.
- Przewodnik po kopiach zapasowych zawiera teraz gotowe polecenia do ich przywracania, na Kubernetesie i z Docker Compose.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja dodaje dwie tabele i usuwa decyzje, których baza źródłowa zniknęła z katalogu już wcześniej.
- **Jeśli Hypatia wysyła pocztę, po aktualizacji zapisz raz ustawienia poczty.** Administrator/ka otwiera **Ustawienia**, potem **Poczta wychodząca**, sprawdza wartości, wpisuje ponownie hasło, jeśli serwer poczty go wymaga, i zapisuje. Do tego czasu nic nie zostanie wysłane: nikt nie zresetuje hasła, a osoby, które logują się kodem z e-maila, się nie zalogują.
- Najpierw upewnij się, że choć jedno konto administratora pozwala zalogować się bez takiego kodu.
- Po aktualizacji odśwież otwarte strony Hypatii.`,
  },
  {
    version: "0.36.0",
    date: "2026-12-31",
    en: `- **Single sign-on is set in the app.** An administrator fills in a form on the page **Settings**: the provider (Okta, for example), the client ID and the client secret. The form shows the two addresses to register at the provider, ready to copy. No restart is needed.
- **Only what was tested is used.** A test sign-in goes to the provider and comes back. If it passes, these settings are the ones people sign in with. If it does not, Hypatia says what to check, and nothing changes for anybody. A later change of the provider waits for its own test, and people go on signing in as before.
- **You decide who gets an account.** Hypatia creates an account at the first sign-in only if you allow it, and you can limit it to the e-mail domains you name. At first it is off: only people who already have an account can sign in.
- **An administrator can always get in with a password.** Single sign-on can be switched on only while an administrator has a password, and the last administrator who has one can be neither deleted nor made an ordinary user.
- **Questions before you switch.** Before you switch single sign-on off, Hypatia says how many accounts have no password and cannot sign in without it.

**Good to know**
- The client secret is stored encrypted, is never shown again, and is only used for the provider and client ID it was entered for. If you change one of them, you enter it again.
- If you move to another provider, people linked to the old one cannot sign in through the new one until an administrator unlinks their accounts on the page **Users**. The form warns you about it.
- Switching single sign-on off signs nobody out.

**Before you update**
- Take a backup of the database first, as always. This update adds a table.
- **If you use single sign-on, set it up again after the update.** It is off until an administrator fills in the form, passes the test and switches it on. The old settings (\`SSO_…\` variables) are no longer read, and nothing is copied from them. Until then, people without a password cannot sign in.
- Make sure first that one administrator has a password and can sign in with it, and have the client secret at hand.
- If accounts were created at the first sign-in until now, switch that on in the form. It is off after the update.
- Reload the Hypatia pages you have open after the update.`,
    pl: `- **Logowanie jednokrotne (SSO) ustawia się w aplikacji.** Administrator/ka wypełnia formularz na stronie **Ustawienia**: dostawca (na przykład Okta), identyfikator klienta i sekret klienta. Formularz pokazuje dwa adresy do zarejestrowania u dostawcy, gotowe do skopiowania. Nie trzeba niczego uruchamiać ponownie.
- **Działa tylko to, co przeszło test.** Test logowania prowadzi do dostawcy i z powrotem. Jeśli się uda, ludzie logują się właśnie z tymi ustawieniami. Jeśli nie, Hypatia mówi, co sprawdzić, i dla nikogo nic się nie zmienia. Późniejsza zmiana dostawcy czeka na własny test, a ludzie logują się dalej tak jak dotąd.
- **Decydujesz, kto dostaje konto.** Hypatia tworzy konto przy pierwszym logowaniu tylko wtedy, gdy na to pozwolisz, a krąg osób możesz ograniczyć do wskazanych domen e-mail. Na początku jest to wyłączone: logują się tylko osoby, które mają już konto.
- **Administrator/ka zawsze może się zalogować hasłem.** Logowanie jednokrotne da się włączyć tylko wtedy, gdy jakieś konto administratora ma hasło, a ostatniego takiego konta nie można usunąć ani zmienić w zwykłe konto.
- **Pytanie przed przełączeniem.** Zanim wyłączysz logowanie jednokrotne, Hypatia powie, ile kont nie ma hasła i bez niego się nie zaloguje.

**Warto wiedzieć**
- Sekret klienta jest zapisany w postaci zaszyfrowanej, nie jest już nigdzie pokazywany i służy tylko do dostawcy i identyfikatora klienta, dla których go wpisano. Po zmianie jednego z nich trzeba go wpisać ponownie.
- Po przejściu do innego dostawcy osoby połączone z poprzednim nie zalogują się przez nowego, dopóki administrator/ka nie odłączy ich kont na stronie **Użytkownicy**. Formularz o tym ostrzega.
- Wyłączenie logowania jednokrotnego nikogo nie wylogowuje.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja dodaje jedną tabelę.
- **Jeśli używasz logowania jednokrotnego, po aktualizacji ustaw je na nowo.** Jest wyłączone, dopóki administrator/ka nie wypełni formularza, nie przejdzie testu i go nie włączy. Dawne ustawienia (zmienne \`SSO_…\`) nie są już czytane i nic się z nich nie przenosi. Do tego czasu osoby bez hasła się nie zalogują.
- Najpierw upewnij się, że choć jedno konto administratora ma hasło i da się na nie zalogować, i przygotuj sekret klienta.
- Jeśli dotąd konta powstawały przy pierwszym logowaniu, włącz to w formularzu. Po aktualizacji jest wyłączone.
- Po aktualizacji odśwież otwarte strony Hypatii.`,
  },
  {
    version: "0.35.1",
    date: "2026-12-31",
    en: `- **Hypatia asks before you turn agent access on.** It says how many API keys start working at once, and how many of them write without approval. If a key should no longer work, you can revoke it first.
- **The history keeps the note of a removed reference to Toadie**, in full, whoever removed it. It already did so for links.
- **A blocked request of an agent ends sooner.** When the database is busy while Hypatia checks the agent's key, the request now ends after about 5 seconds and frees its database connection. Before, it could take 30 seconds.

**Good to know**
- What somebody writes in the note of a reference stays readable in the history after the reference is removed. Do not put passwords or other secrets in notes.
- Notes of references that were removed before this update cannot be brought back.

**Before you update**
- Take a backup of the database first, as always. This update changes nothing in the database if you already have 0.35.0.
- Reload the Hypatia pages you have open after the update.`,
    pl: `- **Hypatia pyta, zanim włączysz dostęp agentów.** Mówi, ile kluczy API zacznie od razu działać i ile z nich pozwala na zapis bez zatwierdzenia. Jeśli któryś klucz nie powinien już działać, możesz go najpierw unieważnić.
- **Historia zachowuje notatkę usuniętego odniesienia do Toadie**, w całości i niezależnie od tego, kto je usunął. Przy powiązaniach działało to już wcześniej.
- **Zablokowane zapytanie agenta kończy się szybciej.** Gdy baza danych jest zajęta, a Hypatia sprawdza klucz agenta, zapytanie kończy się teraz po około 5 sekundach i zwalnia połączenie z bazą. Wcześniej mogło to trwać 30 sekund.

**Warto wiedzieć**
- To, co ktoś wpisze w notatce odniesienia, można przeczytać w historii także po jego usunięciu. Nie wpisuj w notatkach haseł ani innych poufnych danych.
- Notatek odniesień usuniętych przed tą aktualizacją nie da się odzyskać.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Jeśli masz już wersję 0.35.0, ta aktualizacja niczego w niej nie zmienia.
- Po aktualizacji odśwież otwarte strony Hypatii.`,
  },
  {
    version: "0.35.0",
    date: "2026-12-31",
    en: `- **Agent access is a switch in the app.** An administrator turns the access of agents over MCP on and off on the page **Settings**. It counts at once, without a restart. The card shows the address that agents use. Before you turn it off, Hypatia says how many API keys stop working.
- **Telemetry is a switch too**, on the same page. While it is off, Hypatia collects no figures about itself; those collected earlier stay. The time it was off is not counted when you turn it on again.
- **Integration clients** and the telemetry panel say so when their switch is off.
- Signing up for the mail about suggestions now says that mail is unavailable when the mail settings cannot be read, instead of a general error.

**Before you update**
- Take a backup of the database first, as always. This update adds a table.
- **Turn agent access on after the update.** It is off until an administrator turns it on once, so agents stop until then. Their keys are kept.
- \`INTEGRATION_ENABLED\` and \`TELEMETRY_ENABLED\` are no longer read, and nothing is copied from them. Telemetry is on after the update, also where it was off before.
- Reload the Hypatia pages you have open after the update.`,
    pl: `- **Dostęp agentów to teraz przełącznik w aplikacji.** Administrator/ka włącza i wyłącza dostęp agentów przez MCP na stronie **Ustawienia**. Zmiana działa od razu, bez ponownego uruchamiania. Karta pokazuje adres, z którego korzystają agenci. Zanim wyłączysz dostęp, Hypatia powie, ile kluczy API przestanie działać.
- **Telemetria też ma swój przełącznik**, na tej samej stronie. Gdy jest wyłączona, Hypatia nie zbiera pomiarów własnego działania, a zebrane wcześniej zostają. Po ponownym włączeniu czas przerwy nie jest wliczany.
- Strona **Klienci integracyjni** i panel telemetrii informują, gdy ich przełącznik jest wyłączony.
- Gdy nie da się odczytać ustawień poczty, zapis na e-maile o sugestiach mówi teraz, że poczta jest niedostępna, a nie pokazuje ogólnego błędu.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja dodaje jedną tabelę.
- **Po aktualizacji włącz dostęp agentów.** Jest wyłączony, dopóki administrator/ka nie włączy go jeden raz, więc do tego czasu agenci nie działają. Ich klucze zostają.
- Zmienne \`INTEGRATION_ENABLED\` i \`TELEMETRY_ENABLED\` nie są już czytane i nic się z nich nie przenosi. Telemetria jest po aktualizacji włączona, także tam, gdzie wcześniej była wyłączona.
- Po aktualizacji odśwież otwarte strony Hypatii.`,
  },
  {
    version: "0.34.0",
    date: "2026-12-31",
    en: `- **Mail is set in the app.** An administrator finds the new page **Settings** under Administration and sets there which mail server Hypatia uses, from which address it writes and which address its links start with. A save counts at once, without a restart.
- **Send a test mail before you save.** It goes to your own address with the values you typed. If it does not go, Hypatia says what to check: the host, the encryption, the password or the address.
- **A warning before a mistake that locks people out.** Before you switch mail off or save settings without a successful test, Hypatia says how many people sign in with a code sent by mail, and how many of them are administrators.
- **Mail servers with TLS from the start** (usually port 465) work too, beside STARTTLS.
- **Fewer lost and double mails.** Hypatia now tells better whether a mail server took a mail before it sends it again.

**Good to know**
- The mail password is stored encrypted, is never shown again, and is only used for the server it was entered for. If you change the server, you enter it again.
- A mail server with a certificate of your own authority still needs that authority in the trust store of the server.

**Before you update**
- Take a backup of the database first, as always. This update adds a table.
- **Fill in the mail form after the update.** The old settings (\`MAIL_…\` and \`SMTP_…\` variables) are no longer read and nothing is copied from them. Until then a production installation sends no mail: nobody can reset a password, and whoever signs in with a mailed code cannot sign in. Make sure first that one administrator can sign in without a code.
- If you use single sign-on, set \`SSO_REDIRECT_URI\` before the update. Without it Hypatia does not start.
- Reload the Hypatia pages you have open after the update.`,
    pl: `- **Pocztę ustawia się w aplikacji.** Administrator/ka ma w części Administracja nową stronę **Ustawienia**, a na niej: przez jaki serwer pocztowy Hypatia wysyła e-maile, z jakiego adresu i od jakiego adresu zaczynają się linki. Zapis działa od razu, bez ponownego uruchamiania.
- **Przed zapisem wyślij testowy e-mail.** Trafi na Twój adres, z wpisanymi właśnie wartościami. Jeśli nie wyjdzie, Hypatia powie, co sprawdzić: host, szyfrowanie, hasło czy adres.
- **Ostrzeżenie przed pomyłką, która odcina ludzi od aplikacji.** Zanim wyłączysz pocztę albo zapiszesz ustawienia bez udanego testu, Hypatia powie, ile osób loguje się kodem wysyłanym e-mailem i ile z tych kont to konta administratorów.
- **Serwery pocztowe z TLS od początku połączenia** (zwykle port 465) też już działają, obok STARTTLS.
- **Mniej zgubionych i podwójnych e-maili.** Hypatia lepiej rozpoznaje, czy serwer pocztowy przyjął e-mail, zanim wyśle go ponownie.

**Warto wiedzieć**
- Hasło do poczty jest zapisane w postaci zaszyfrowanej, nie jest już nigdzie pokazywane i służy tylko do serwera, dla którego je wpisano. Po zmianie serwera trzeba je wpisać ponownie.
- Serwer pocztowy z certyfikatem Twojego własnego urzędu nadal wymaga dodania tego urzędu do magazynu zaufanych certyfikatów serwera.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja dodaje jedną tabelę.
- **Po aktualizacji wypełnij formularz poczty.** Dawne ustawienia (zmienne \`MAIL_…\` i \`SMTP_…\`) nie są już czytane i nic się z nich nie przenosi. Do tego czasu instalacja produkcyjna nie wysyła e-maili: nikt nie zresetuje hasła, a kto loguje się kodem z e-maila, nie zaloguje się. Najpierw upewnij się, że choć jedno konto administratora może się zalogować bez kodu.
- Jeśli używasz logowania jednokrotnego (SSO), ustaw \`SSO_REDIRECT_URI\` przed aktualizacją. Bez tego Hypatia się nie uruchomi.
- Po aktualizacji odśwież otwarte strony Hypatii.`,
  },
  {
    version: "0.33.4",
    date: "2026-12-30",
    en: `- **One busy agent no longer keeps the others out.** Hypatia answers four requests of agents at a time. One key now gets at most two of these places, and when several keys are waiting they take turns.
- **An agent's request waits for its turn.** Before, a request that found every place taken was refused at once. Now it waits up to five seconds first, so an agent that makes several short calls together gets all its answers.
- **A slow read by an agent stops after about five seconds**, in the database too. Before, most of them could keep the database working for up to 30 seconds.

**Good to know**
- An agent that works alone now has two requests running at once instead of four. The others wait for their turn.
- Nothing changes for people who use Hypatia in the browser.

**Before you update**
- Take a backup of the database first, as always. This update changes nothing in the database if you already have 0.33.0 or newer.
- Reload the Hypatia pages you have open after the update.`,
    pl: `- **Jeden zajęty agent nie blokuje już pozostałych.** Hypatia obsługuje jednocześnie cztery żądania agentów. Jeden klucz zajmuje teraz najwyżej dwa z tych miejsc, a gdy czeka kilka kluczy, obsługuje je na zmianę.
- **Żądanie agenta czeka na swoją kolej.** Wcześniej, gdy wszystkie miejsca były zajęte, Hypatia od razu je odrzucała. Teraz żądanie czeka najpierw do pięciu sekund, więc agent, który wysyła naraz kilka krótkich wywołań, dostaje wszystkie odpowiedzi.
- **Powolny odczyt agenta kończy się po około pięciu sekundach**, także w bazie danych. Wcześniej większość takich odczytów mogła zajmować bazę nawet przez 30 sekund.

**Warto wiedzieć**
- Agent, który pracuje sam, ma teraz naraz dwa działające żądania zamiast czterech. Pozostałe czekają na swoją kolej.
- Dla osób, które korzystają z Hypatii w przeglądarce, nic się nie zmienia.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Jeśli masz już wersję 0.33.0 lub nowszą, ta aktualizacja niczego w niej nie zmienia.
- Po aktualizacji odśwież otwarte strony Hypatii.`,
  },
  {
    version: "0.33.3",
    date: "2026-12-30",
    en: `- **The note of a link no longer gets lost with the link.** When an agent suggests removing a link, the list of suggestions and the asset's page now show the note that would go with it. A long note that nobody opened is counted before you approve several suggestions at once.
- **The history keeps the note of a removed link**, in full and on both of its ends, whoever removed it. This also holds when a link goes because its database was deleted from the catalog.
- **ClickHouse gets each question of an import once.** Before, Hypatia could ask again by itself when the server was busy or the connection broke.

**Good to know**
- What somebody writes in a note stays readable in the history after the link is removed. Do not put passwords or other secrets in notes.
- Notes of links that were removed before this update cannot be brought back.

**Before you update**
- Take a backup of the database first, as always. This update changes nothing in the database if you already have 0.33.0 or newer.
- Reload the Hypatia pages you have open after the update.`,
    pl: `- **Notatka powiązania nie ginie już razem z nim.** Gdy agent proponuje usunięcie powiązania, lista propozycji i strona zasobu pokazują teraz notatkę, która zniknęłaby razem z nim. Długa notatka, której nikt nie rozwinął, jest liczona, zanim zatwierdzisz kilka propozycji naraz.
- **Historia zachowuje notatkę usuniętego powiązania**, w całości i po obu jego stronach, niezależnie od tego, kto je usunął. Dotyczy to także powiązań, które znikają, bo ich bazę danych usunięto z katalogu.
- **ClickHouse dostaje każde pytanie importu tylko raz.** Wcześniej Hypatia mogła sama zapytać ponownie, gdy serwer był zajęty albo połączenie się zerwało.

**Warto wiedzieć**
- To, co ktoś wpisze w notatce, można przeczytać w historii także po usunięciu powiązania. Nie wpisuj w notatkach haseł ani innych poufnych danych.
- Notatek powiązań usuniętych przed tą aktualizacją nie da się odzyskać.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Jeśli masz już wersję 0.33.0 lub nowszą, ta aktualizacja niczego w niej nie zmienia.
- Po aktualizacji odśwież otwarte strony Hypatii.`,
  },
  {
    version: "0.33.2",
    date: "2026-12-30",
    en: `- **Up-to-date libraries.** Hypatia's pages and the interface for agents (MCP) use the current versions of the libraries they are built on.
- **More rare characters in Hypatia's own font.** The new version of the Inter font covers more of them.

**Good to know**
- An agent that calls a tool Hypatia does not have now gets an error of the MCP protocol (\`-32602\`) instead of a tool result marked as an error.

**Before you update**
- Take a backup of the database first, as always. This update changes nothing in the database if you already have 0.33.0 or 0.33.1.
- Reload the Hypatia pages you have open after the update.`,
    pl: `- **Aktualne biblioteki.** Strony Hypatii i interfejs dla agentów (MCP) korzystają z bieżących wersji bibliotek, na których są zbudowane.
- **Więcej rzadkich znaków we własnym kroju pisma Hypatii.** Nowa wersja kroju Inter obejmuje ich więcej.

**Warto wiedzieć**
- Agent, który wywoła narzędzie, jakiego Hypatia nie ma, dostaje teraz błąd protokołu MCP (\`-32602\`), a nie wynik narzędzia oznaczony jako błąd.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Jeśli masz już wersję 0.33.0 lub 0.33.1, ta aktualizacja niczego w niej nie zmienia.
- Po aktualizacji odśwież otwarte strony Hypatii.`,
  },
  {
    version: "0.33.1",
    date: "2026-12-30",
    en: `- **Signing in through your company account is more reliable.** Hypatia now sends the one-time sign-in code to the identity provider only once, also when the provider is busy. Before, a second attempt could make the sign-in fail.
- **Limited integration keys learn less about Toadie.** A key that sees only some of the databases could work out the names of Toadie's entities letter by letter in the query language. It can now only ask for a whole name.
- **Reading Toadie with thousands of links no longer gets stuck.** Right after many links were added at once, a reading could run out of time and had to be repeated later.

**Before you update**
- Take a backup of the database first, as always. This update changes nothing in the database if you already have 0.33.0.
- If an agent with a limited key searches \`toadieUsers\` by part of a name, change its query to the whole name.`,
    pl: `- **Logowanie kontem firmowym jest pewniejsze.** Hypatia wysyła jednorazowy kod logowania do dostawcy tożsamości tylko raz, także wtedy, gdy dostawca jest zajęty. Wcześniej druga próba mogła sprawić, że logowanie się nie udawało.
- **Ograniczone klucze integracji dowiadują się mniej o Toadie.** Klucz, który widzi tylko część baz danych, mógł w języku zapytań odgadnąć nazwy encji Toadie litera po literze. Teraz może pytać tylko o całą nazwę.
- **Odczyt Toadie przy tysiącach odniesień już się nie zacina.** Tuż po dodaniu wielu odniesień naraz odczyt mógł przekroczyć limit czasu i trzeba go było później powtórzyć.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Jeśli masz już wersję 0.33.0, ta aktualizacja niczego w niej nie zmienia.
- Jeśli agent z ograniczonym kluczem szuka w \`toadieUsers\` po części nazwy, zmień jego zapytanie na całą nazwę.`,
  },
  {
    version: "0.33.0",
    date: "2026-12-30",
    en: `- **Suggested links follow a rename in Toadie.** When an entity is renamed while a suggested link to it waits, the suggestion still means that entity. It shows the new name, with the old one beneath, and you can approve it as usual.
- **A "no" follows a rename too.** When you reject a suggested link, the same link stays refused after the entity gets another name.
- **Owners and links approved together.** When you approve an owner together with "Same as" links for the same asset, the warning now looks at the owner that Toadie will name afterwards. Where that cannot be known, it says "may".
- **No note gets lost.** When two agents suggest a link to the same entity with different notes, you choose which one to keep, also when they call the entity by its old and its new name.

**Good to know**
- Links that were already waiting before this update do not follow a rename. They are judged by their names, as before.

**Before you update**
- Take a backup of the database first, as always. This update adds columns when Hypatia starts. Your data stays as it is.
- Stop the old version before you start the new one. The two must not run on the same database at the same time.
- Reload the Hypatia pages you have open after the update.`,
    pl: `- **Proponowane odniesienia podążają za zmianą nazwy w Toadie.** Gdy encja zmieni nazwę, a odniesienie do niej czeka na decyzję, propozycja nadal dotyczy tej samej encji. Pokazuje nową nazwę, a pod nią starą, i można ją zatwierdzić jak zwykle.
- **Odmowa też podąża za zmianą nazwy.** Gdy odrzucisz proponowane odniesienie, to samo odniesienie pozostaje odrzucone także po zmianie nazwy encji.
- **Właściciele i odniesienia zatwierdzane razem.** Gdy zatwierdzasz właściciela razem z odniesieniami „To samo co” dla tego samego zasobu, ostrzeżenie bierze pod uwagę właściciela, którego Toadie wskaże potem. Tam, gdzie nie da się tego ustalić, mówi, że „może”.
- **Żadna notatka nie ginie.** Gdy dwa agenty proponują odniesienie do tej samej encji z różnymi notatkami, wybierasz, którą zachować, także wtedy, gdy nazywają encję starą i nową nazwą.

**Warto wiedzieć**
- Odniesienia, które czekały już przed tą aktualizacją, nie podążają za zmianą nazwy. Są oceniane po nazwach, tak jak dotąd.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja dodaje kolumny przy starcie Hypatii. Twoje dane pozostają bez zmian.
- Zatrzymaj starą wersję, zanim uruchomisz nową. Nie mogą działać jednocześnie na tej samej bazie danych.
- Po aktualizacji odśwież otwarte strony Hypatii.`,
  },
  {
    version: "0.32.0",
    date: "2026-12-29",
    en: `- **See how many owners wait for a decision.** The menu shows the number beside "Owners to decide", and the overview has a line with a link to them. Both appear only where Hypatia reads Toadie.
- **A warning before you approve another owner than Toadie's.** When an agent suggests an owner and Toadie names a different one, the suggestion, the approval dialog and the bar for several suggestions say so. You can still approve it. The asset then waits under "Owners to decide".
- **Change the note of a suggested link to Toadie.** "Edit and approve" now works for these links too. You can rewrite the agent's note or leave it empty.
- **"Approve anyway" covers only what you saw.** If something else gets in the way of a suggestion while the dialog is open, nothing is approved and Hypatia asks you to look again.

**Good to know**
- A change to the same table or column by somebody else can also make you look again, even when it has nothing to do with the suggestion.

**Before you update**
- Take a backup of the database first, as always. This update changes nothing in the database.
- Reload the Hypatia pages you have open after the update. On a page that was not reloaded, "Approve anyway" is refused.`,
    pl: `- **Widać, ilu właścicieli czeka na decyzję.** Menu pokazuje liczbę obok „Właściciele do rozstrzygnięcia”, a przegląd ma wiersz z linkiem do nich. Jedno i drugie pojawia się tylko tam, gdzie Hypatia odczytuje Toadie.
- **Ostrzeżenie, gdy zatwierdzasz innego właściciela niż ten z Toadie.** Gdy agent proponuje właściciela, a Toadie wskazuje innego, mówi o tym propozycja, okno zatwierdzania i pasek dla wielu propozycji. Nadal możesz ją zatwierdzić. Zasób czeka potem na liście „Właściciele do rozstrzygnięcia”.
- **Zmiana notatki przy proponowanym odniesieniu do Toadie.** „Zmień i zatwierdź” działa teraz także dla tych odniesień. Możesz przepisać notatkę agenta albo zostawić ją pustą.
- **„Zatwierdź mimo to” obejmuje tylko to, co było widać.** Jeśli przy otwartym oknie pojawi się kolejna przeszkoda, nic nie zostanie zatwierdzone, a Hypatia poprosi, żeby spojrzeć jeszcze raz.

**Warto wiedzieć**
- Cudza zmiana w tej samej tabeli lub kolumnie też może sprawić, że trzeba będzie spojrzeć jeszcze raz, nawet jeśli nie dotyczy propozycji.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja niczego w niej nie zmienia.
- Po aktualizacji odśwież otwarte strony Hypatii. Na nieodświeżonej stronie „Zatwierdź mimo to” zostanie odrzucone.`,
  },
  {
    version: "0.31.0",
    date: "2026-12-29",
    en: `- **Agents see the links to Toadie.** An agent that reads a database, schema or table now learns which entity of Toadie it is the same as, what uses it, and the note somebody left.
- **Agents suggest links, you decide.** An agent whose key needs approval can suggest adding or removing a link to Toadie. On the Suggestions page you see the entity, the agent's note and who would become the owner.
- **A warning about owners.** Before you approve several suggestions at once, the page says which of them can change an owner.
- **Keys without approval act at once.** They add and remove links to Toadie directly. The page and the history of the asset show that it came through an agent.

**Good to know**
- A "Same as" link can decide who owns an asset and everything below it. A key with "Write, without approval" can therefore change owners that come from Toadie. An owner set by hand stays.
- Agents are not told which teams or people of Toadie an asset is linked to, and their queries no longer find assets by them.
- A key that sees only some databases learns how many entities use one, not which.
- While Hypatia reads Toadie, an agent cannot link to an entity that Hypatia has not read yet.

**Before you update**
- Take a backup of the database first, as always. This update adds columns to the suggestions when Hypatia starts. Your data stays as it is.
- Reload the Hypatia pages you have open after the update.`,
    pl: `- **Agenci widzą odniesienia do Toadie.** Agent, który czyta bazę, schemat lub tabelę, dowiaduje się teraz, z którą encją w Toadie są tym samym, co z nich korzysta i jaką notatkę ktoś zostawił.
- **Agenci proponują, ty decydujesz.** Agent, którego klucz wymaga zatwierdzenia, może zaproponować dodanie lub usunięcie odniesienia do Toadie. Na stronie Propozycje widać encję, notatkę agenta i to, kto zostałby właścicielem.
- **Ostrzeżenie o właścicielach.** Zanim zatwierdzisz kilka propozycji naraz, strona powie, które z nich mogą zmienić właściciela.
- **Klucze bez zatwierdzania działają od razu.** Same dodają i usuwają odniesienia do Toadie. Strona i historia zasobu pokazują, że zrobił to agent.

**Warto wiedzieć**
- Odniesienie „To samo co” może decydować o tym, kto jest właścicielem zasobu i wszystkiego poniżej. Klucz „Zapis bez zatwierdzenia” może więc zmienić właściciela, który pochodzi z Toadie. Właściciel ustawiony ręcznie zostaje.
- Agenci nie dowiadują się, z jakimi zespołami lub osobami z Toadie powiązany jest zasób, a ich zapytania już po nich nie szukają.
- Klucz, który widzi tylko niektóre bazy, dowiaduje się, ile encji korzysta z bazy, ale nie które.
- Gdy Hypatia odczytuje Toadie, agent nie doda odniesienia do encji, której Hypatia jeszcze nie zna.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja dodaje kolumny do propozycji przy starcie Hypatii. Twoje dane pozostają bez zmian.
- Po aktualizacji odśwież otwarte strony Hypatii.`,
  },
  {
    version: "0.30.1",
    date: "2026-12-29",
    en: `- **Forms always open fresh.** If you closed a form and at once opened it for something else, it could keep what you had typed before, and saving wrote that over the other entry. This is fixed for databases, classifications, saved queries, schema documents and the notes you give with a decision.

**Before you update**
- Take a backup of the database first, as always. This update changes nothing in the database.
- Reload the Hypatia pages you have open after the update.`,
    pl: `- **Formularze zawsze otwierają się od nowa.** Jeśli po zamknięciu formularza od razu otwarto go dla czegoś innego, mógł zachować wpisany wcześniej tekst, a zapis nadpisywał nim ten drugi wpis. Dotyczyło to baz danych, klasyfikacji, zapisanych zapytań, dokumentów ze schematem i uwag podawanych przy decyzji. Już działa poprawnie.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja niczego w niej nie zmienia.
- Po aktualizacji odśwież otwarte strony Hypatii.`,
  },
  {
    version: "0.30.0",
    date: "2026-12-29",
    en: `- **Owners follow your teams in Toadie.** On the Owners page, an administrator ties an owner to a team of Toadie. Every database, schema or table that is "Same as" an entity of that team then has this owner, and so does everything below it. When the entity moves to another team, the owner follows.
- **The owner's name follows too.** A tied owner takes the team's name from Toadie, until you give it a name of your own.
- **You decide when the two differ.** If somebody set another owner by hand, that one stays in effect. The asset's page says what Toadie says and offers two answers: keep the owner, or follow Toadie. You are asked again only when one of the two changes.
- **Owners to decide.** The new page lists all such assets. You can answer for several at once.
- **See where an owner comes from.** Pages say whether an owner was set by hand, comes from Toadie or is inherited. If a team of Toadie gives no owner, the Toadie card says why.
- **Find by owner as before.** Filters, the graph, the lineage and queries count the owners from Toadie. The new property \`toadieOwner\` finds what Toadie says: \`MATCH (t:Table) WHERE t.toadieOwner <> t.ownOwner RETURN t\`.

**Good to know**
- Nothing changes until an administrator ties the first owner to a team.
- An entity that names several teams gives no owner.
- If an administrator switches reading Toadie off, the owners from Toadie stop counting. Owners set by hand stay. If Toadie is only unreachable for a while, nothing changes.
- Agents see which owner counts, but only people can answer the question.

**Before you update**
- Take a backup of the database first, as always. This update adds columns to the owners and one small table when Hypatia starts. Your data stays as it is.
- If PgBouncer runs between Hypatia and its PostgreSQL, add \`jit\` to its \`ignore_startup_parameters\` first. Otherwise Hypatia does not start.
- Reload the Hypatia pages you have open after the update.`,
    pl: `- **Właściciele idą za zespołami z Toadie.** Na stronie Właściciele administrator wiąże właściciela z zespołem z Toadie. Każda baza, schemat lub tabela, która jest „To samo co” encja tego zespołu, ma wtedy tego właściciela, tak samo jak wszystko poniżej. Gdy encja przejdzie do innego zespołu, właściciel zmieni się razem z nią.
- **Nazwa właściciela też się zmienia.** Powiązany właściciel przejmuje nazwę zespołu z Toadie, dopóki nie nadasz mu własnej.
- **Ty decydujesz, gdy właściciele się różnią.** Jeśli ktoś ustawił ręcznie innego właściciela, to on nadal obowiązuje. Strona zasobu mówi, kto jest właścicielem według Toadie, i daje dwie odpowiedzi: zostawić właściciela albo przyjąć tego z Toadie. Pytanie wraca tylko wtedy, gdy zmieni się któryś z nich.
- **Właściciele do rozstrzygnięcia.** Nowa strona pokazuje wszystkie takie zasoby. Możesz odpowiedzieć dla kilku naraz.
- **Widać, skąd jest właściciel.** Strony mówią, czy właściciela ustawiono ręcznie, czy pochodzi z Toadie, czy jest odziedziczony. Jeśli zespół z Toadie nie daje właściciela, karta Toadie wyjaśnia dlaczego.
- **Szukaj po właścicielu jak dotąd.** Filtry, graf, pochodzenie i zapytania uwzględniają właścicieli z Toadie. Nowa właściwość \`toadieOwner\` znajduje to, co mówi Toadie: \`MATCH (t:Table) WHERE t.toadieOwner <> t.ownOwner RETURN t\`.

**Warto wiedzieć**
- Nic się nie zmieni, dopóki administrator nie powiąże pierwszego właściciela z zespołem.
- Encja, która wskazuje kilka zespołów, nie daje właściciela.
- Jeśli administrator wyłączy odczytywanie Toadie, właściciele z Toadie przestają obowiązywać. Ustawieni ręcznie zostają. Gdy Toadie jest tylko chwilowo niedostępne, nic się nie zmienia.
- Agenci widzą, który właściciel obowiązuje, ale na pytanie odpowiadają tylko ludzie.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja dodaje kolumny do właścicieli i jedną małą tabelę przy starcie Hypatii. Twoje dane pozostają bez zmian.
- Jeśli między Hypatią a jej bazą PostgreSQL działa PgBouncer, najpierw dodaj \`jit\` do jego \`ignore_startup_parameters\`. Bez tego Hypatia się nie uruchomi.
- Po aktualizacji odśwież otwarte strony Hypatii.`,
  },
  {
    version: "0.29.0",
    date: "2026-12-28",
    en: `- **See who uses a database.** When a database, schema or table is linked to its entity in Toadie, its page shows who uses it according to Toadie, with their teams. Tables and columns below show it too.
- **Nobody is an answer too.** When Toadie knows the entity and names nobody who uses it, the page says so.
- **You decide what counts as use.** In the connection to Toadie, an administrator picks the relations that mean use. Hypatia suggests the ones it finds in your Toadie, and a change counts at once.
- **Ask for it in a query.** The new list \`toadieUsers\` finds, for example, every database that one service uses: \`MATCH (d:Database) WHERE 'service checkout' IN d.toadieUsers RETURN d\`.

**Good to know**
- This needs a connected Toadie, its address for links and a "Same as" link. "Used by" links that people add stay as they are.
- Only direct use is shown. A service that uses a dataset stored in a database is not listed at the database.

**Before you update**
- Take a backup of the database first, as always. This update adds one column to a small table when Hypatia starts. Your data stays as it is.
- Reload the Hypatia pages you have open after the update.`,
    pl: `- **Zobacz, kto używa bazy.** Gdy baza, schemat lub tabela jest powiązana ze swoją encją w Toadie, jej strona pokazuje, kto jej używa według Toadie, razem z zespołami. Widać to też na stronach tabel i kolumn poniżej.
- **„Nikt” to też odpowiedź.** Gdy Toadie zna encję i nie wskazuje nikogo, kto jej używa, strona o tym mówi.
- **Ty decydujesz, co oznacza używanie.** W połączeniu z Toadie administrator wybiera relacje, które oznaczają używanie. Hypatia podpowiada te, które znajduje w Twoim Toadie, a zmiana działa od razu.
- **Zapytaj o to w zapytaniu.** Nowa lista \`toadieUsers\` znajduje na przykład wszystkie bazy, których używa jeden serwis: \`MATCH (d:Database) WHERE 'service checkout' IN d.toadieUsers RETURN d\`.

**Warto wiedzieć**
- Potrzebne jest połączenie z Toadie, adres do linków i link „To samo co”. Linki „Używane przez”, które dodają ludzie, pozostają bez zmian.
- Widać tylko bezpośrednie używanie. Serwis, który używa zbioru danych przechowywanego w bazie, nie pojawia się przy tej bazie.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja dodaje jedną kolumnę do małej tabeli przy starcie Hypatii. Twoje dane pozostają bez zmian.
- Po aktualizacji odśwież otwarte strony Hypatii.`,
  },
  {
    version: "0.28.1",
    date: "2026-12-28",
    en: `- **Connect Toadie in Hypatia itself.** An administrator now sets the connection on the page "Integration clients", under "Reading Toadie": the server address, the address for links, the API key, how often to read, and a switch. It used to take settings on the server and a restart.
- **Test before you save.** "Test connection" says in words whether Toadie can be reached and accepts the key. Saving takes effect at once.

**Good to know**
- The key is stored encrypted and is never shown again. It is only ever sent to the address it was saved with, so a new server address needs the key again.
- You still create the key in Toadie, with the scope "read", for Hypatia alone.

**Before you update**
- Take a backup of the database first, as always. This update adds one small table to the database when Hypatia starts. Your data stays as it is.
- Hypatia no longer uses any TOADIE setting, so you can delete them. If you had set the address for links as TOADIE_BROWSER_URL, enter it on the page: until then pages show nothing about Toadie. The links you added are kept and come back with the address. If you had turned reading on, connect Toadie again there too.
- Reload the Hypatia pages you have open after the update.`,
    pl: `- **Połącz Toadie w samej Hypatii.** Administrator ustawia teraz połączenie na stronie „Klienci integracyjni”, w karcie „Odczyt z Toadie”: adres serwera, adres do linków, klucz API, częstotliwość odczytu i przełącznik. Dotąd wymagało to ustawień na serwerze i ponownego uruchomienia.
- **Sprawdź, zanim zapiszesz.** „Testuj połączenie” mówi wprost, czy Toadie odpowiada i przyjmuje klucz. Zapisane zmiany działają od razu.

**Warto wiedzieć**
- Klucz jest przechowywany w postaci zaszyfrowanej i nigdy nie jest ponownie pokazywany. Jest wysyłany wyłącznie pod adres, z którym go zapisano, więc nowy adres serwera wymaga ponownego wpisania klucza.
- Klucz nadal tworzysz w Toadie, z zakresem „read”, tylko dla Hypatii.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja dodaje do bazy jedną małą tabelę przy starcie Hypatii. Twoje dane pozostają bez zmian.
- Hypatia nie używa już żadnych ustawień TOADIE, więc możesz je usunąć. Jeśli adres do linków był ustawiony jako TOADIE_BROWSER_URL, wpisz go na tej stronie: do tego czasu strony nie pokazują nic o Toadie. Dodane linki pozostają i wrócą razem z adresem. Jeśli odczyt był włączony, połącz tam Toadie ponownie.
- Po aktualizacji odśwież otwarte strony Hypatii.`,
  },
  {
    version: "0.28.0",
    date: "2026-12-28",
    en: `- **Links to Toadie show names.** When Hypatia may read your Toadie, a link shows the entity's title in place of its blueprint and identifier. When the entity is renamed in Toadie, the link follows it.
- **Find the entity by its name.** When you add a link, search for the entity in Toadie and pick it. Pasting its address and typing its name still work.
- **You see when something is gone.** A link says when its entity is no longer in Toadie, with its last title, or when Toadie has no such entity, for example because of a typing mistake. No link disappears by itself.
- **The page "Integration clients" shows how the reading goes:** when Toadie was last read and what went wrong. An administrator can have it read at once.

**Good to know**
- This is off until the administrator of Hypatia turns it on. It needs the address of Toadie and a Toadie key with the scope "read". The README says how.
- Hypatia only reads from Toadie and changes nothing there. It keeps the titles, names, teams and relations of entities, not their other properties.
- It reads every 5 minutes. When Toadie is away, the names stay as they were last read.
- When Toadie was restored from an older backup, or its address changed, Hypatia keeps what it has until an administrator accepts the new data.

**Before you update**
- Take a backup of the database first, as always. This update adds a few tables and columns to the database when Hypatia starts. Your data stays as it is.
- Reload the Hypatia pages you have open after the update.`,
    pl: `- **Odniesienia do Toadie pokazują nazwy.** Gdy Hypatia może czytać Twoje Toadie, odniesienie pokazuje tytuł encji zamiast jej blueprintu i identyfikatora. Gdy ktoś zmieni nazwę encji w Toadie, odniesienie podąży za nią.
- **Znajdź encję po nazwie.** Dodając odniesienie, wyszukaj encję w Toadie i ją wybierz. Nadal możesz też wkleić jej adres albo wpisać nazwę.
- **Widać, gdy czegoś już nie ma.** Odniesienie informuje, że jego encji nie ma już w Toadie, i podaje jej ostatni tytuł, albo że Toadie nie zna takiej encji, na przykład z powodu literówki. Żadne odniesienie nie znika samo.
- **Strona „Klienci integracyjni” pokazuje, jak idzie odczyt:** kiedy ostatnio odczytano Toadie i co się nie udało. Administrator może zlecić odczyt od razu.

**Warto wiedzieć**
- Funkcja jest wyłączona, dopóki administrator Hypatii jej nie włączy. Potrzebne są adres Toadie i klucz Toadie o zakresie „read”. Opis jest w README.
- Hypatia tylko czyta z Toadie i niczego tam nie zmienia. Przechowuje tytuły, nazwy, zespoły i relacje encji, a nie ich pozostałe właściwości.
- Odczyt odbywa się co 5 minut. Gdy Toadie jest niedostępne, zostają nazwy z ostatniego odczytu.
- Gdy Toadie odtworzono ze starszej kopii zapasowej albo zmienił się jego adres, Hypatia zachowuje to, co ma, dopóki administrator nie przyjmie nowych danych.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja dodaje do bazy kilka tabel i kolumn przy starcie Hypatii. Twoje dane pozostają bez zmian.
- Po aktualizacji odśwież otwarte strony Hypatii.`,
  },
  {
    version: "0.27.0",
    date: "2026-12-28",
    en: `- **A column shows which results made from it are to check.** Until now a column's page only said whether the column itself may lack a classification of the columns it is made from. Now it also looks the other way: a second card, "Results to check made from this column", lists the columns that are made from this one and may need its classifications. Results in other databases are there too.
- **You can settle them on the spot.** Mark the result, or say that it does not need the classification, as on the page "Results to check". Below them are the decisions already made and those that no longer apply, and you can take a decision back.

**Good to know**
- The card appears only when there is something to say.
- It shows at most 200 rows and says when there are more.

**Before you update**
- Take a backup of the database first, as always. This update adds one index to the database when Hypatia starts. Your data stays as it is.
- Reload the Hypatia pages you have open after the update.`,
    pl: `- **Kolumna pokazuje, które wyniki z niej powstające są do sprawdzenia.** Dotąd strona kolumny informowała tylko, czy jej samej może brakować klasyfikacji kolumn, z których powstaje. Teraz widać też drugą stronę: nowa karta „Wyniki do sprawdzenia, które powstają z tej kolumny” wymienia kolumny, które z niej powstają i mogą potrzebować jej klasyfikacji. Są tam też wyniki z innych baz.
- **Możesz je rozstrzygnąć od razu.** Oznacz wynik albo zdecyduj, że nie potrzebuje klasyfikacji, tak jak na stronie „Wyniki do sprawdzenia”. Niżej są decyzje już podjęte oraz te, które nie mają już zastosowania. Decyzję możesz też cofnąć.

**Warto wiedzieć**
- Karta pojawia się tylko wtedy, gdy jest co pokazać.
- Pokazuje najwyżej 200 wierszy i informuje, gdy jest ich więcej.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja dodaje do bazy jeden indeks przy starcie Hypatii. Twoje dane pozostają bez zmian.
- Po aktualizacji odśwież otwarte strony Hypatii.`,
  },
  {
    version: "0.26.1",
    date: "2026-12-28",
    en: `- **The history shows what a link said before.** When somebody changes the note of a link or the answer to "What happens to the data", the history now shows the old and the new text. Until now it only said that the link had changed. Changes made before this update still read as they did.
- **A removal deletes only what you have seen.** When you approve the removal of a link although there is a warning, the dialog now shows the note that would be deleted with it. If somebody changes the link meanwhile, Hypatia removes nothing and shows you the link as it is now.
- **A clear answer when a database is busy.** While a database was being imported, saving a change to it could take half a minute and end in a general error. Now Hypatia waits about 5 seconds, names the database and asks you to try again. What you typed stays where it is. The same goes for links, for decisions about suggestions and for changing or deleting a database.

**Good to know**
- The old text of a note now stays in the history, where everybody who is signed in can read it. Do not write passwords or data from your databases in a note.
- Agents are told that the database is busy too, so they can try again.

**Before you update**
- Take a backup of the database first, as always. This update does not change the database's structure.
- Reload the Hypatia pages you have open after the update.`,
    pl: `- **Historia pokazuje, co wcześniej zawierało powiązanie.** Gdy ktoś zmieni notatkę powiązania lub odpowiedź na pytanie „Co dzieje się z danymi”, historia pokazuje teraz starą i nową treść. Dotąd informowała tylko, że powiązanie się zmieniło. Zmiany sprzed tej aktualizacji wyglądają jak dawniej.
- **Usuwasz tylko to, co widzisz.** Gdy mimo ostrzeżenia zatwierdzasz usunięcie powiązania, okno pokazuje teraz notatkę, która zniknie razem z nim. Jeśli ktoś w tym czasie zmieni powiązanie, Hypatia niczego nie usunie i pokaże powiązanie w obecnej postaci.
- **Jasna odpowiedź, gdy baza jest zajęta.** Podczas importu bazy zapisanie zmiany, która jej dotyczy, mogło trwać pół minuty i skończyć się ogólnym błędem. Teraz Hypatia czeka około 5 sekund, podaje nazwę bazy i prosi o ponowienie próby. Wpisana treść zostaje na miejscu. Tak samo jest z powiązaniami, decyzjami o propozycjach oraz zmianą i usuwaniem bazy.

**Warto wiedzieć**
- Stara treść notatki zostaje teraz w historii, gdzie może ją przeczytać każda zalogowana osoba. Nie wpisuj do notatek haseł ani danych ze swoich baz.
- Agenci też dostają informację, że baza jest zajęta, więc mogą spróbować ponownie.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja nie zmienia struktury bazy danych.
- Po aktualizacji odśwież otwarte strony Hypatii.`,
  },
  {
    version: "0.26.0",
    date: "2026-12-28",
    en: `- **An agent can record where an application's data comes from.** A database only knows the origin of the data in its views. What an application copies or calculates is written in its code. Ask your agent to read that code and to record in Hypatia which columns its data comes from. Hypatia itself gives the agent the method: what counts, how to write the note, and what to leave to people.
- **Run it again when the code has changed.** Every note names the application, the file and the function. On the next run the agent finds its earlier links and sends only what is new, wrong or gone. It does not remove links that somebody else entered or change their words. It only adds its own line and keeps that line up to date.
- **Agents can correct a link.** Until now an agent could only add links or suggest removing them. Now it can also suggest another note or another answer to "What happens to the data". The Suggestions page shows what is there now and what would replace it.
- **You approve only what you have seen.** If somebody changes the link while you are deciding about a warning, Hypatia changes nothing and shows you the link as it is now.

**Good to know**
- With a key that needs approval ("Write, with approval"), corrections wait for you like everything else such a key enters. A key without approval applies them at once.
- Foreign keys and other links that a database declares cannot be corrected.

**Before you update**
- Take a backup of the database first, as always. This update does not change the database's structure.
- Reload the Hypatia pages you have open after the update.
- If you go back to an older version, corrections that are still waiting do not appear there. Decide about them first.`,
    pl: `- **Agent może zapisać, skąd pochodzą dane aplikacji.** Baza danych zna tylko pochodzenie danych w swoich widokach. To, co kopiuje lub oblicza aplikacja, jest zapisane w jej kodzie. Poproś agenta, aby przeczytał ten kod i zapisał w Hypatii, z których kolumn pochodzą dane. Metodę podaje agentowi sama Hypatia: co się liczy, jak napisać notatkę i co zostawić ludziom.
- **Uruchom to ponownie, gdy kod się zmieni.** Każda notatka podaje aplikację, plik i funkcję. Przy następnym uruchomieniu agent odnajduje swoje wcześniejsze powiązania i wysyła tylko to, co nowe, błędne lub nieaktualne. Nie usuwa powiązań wprowadzonych przez kogoś innego i nie zmienia ich treści. Dopisuje tylko własny wiersz i dba o jego aktualność.
- **Agenci mogą poprawić powiązanie.** Dotąd agent mógł tylko dodać powiązanie albo zaproponować jego usunięcie. Teraz może też zaproponować inną notatkę lub inną odpowiedź na pytanie „Co dzieje się z danymi”. Strona „Propozycje” pokazuje, co jest teraz i co by to zastąpiło.
- **Zatwierdzasz tylko to, co widzisz.** Jeśli ktoś zmieni powiązanie, gdy podejmujesz decyzję mimo ostrzeżenia, Hypatia niczego nie zmieni i pokaże powiązanie w obecnej postaci.

**Warto wiedzieć**
- Poprawki od klucza, który wymaga zatwierdzenia („Zapis z zatwierdzeniem”), czekają na Twoją decyzję, jak wszystko, co taki klucz wprowadza. Klucz bez zatwierdzania wprowadza je od razu.
- Nie można poprawić kluczy obcych ani innych powiązań, które deklaruje baza danych.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja nie zmienia struktury bazy danych.
- Po aktualizacji odśwież otwarte strony Hypatii.
- Jeśli wrócisz do starszej wersji, oczekujące poprawki nie będą tam widoczne. Najpierw podejmij decyzje o nich.`,
  },
  {
    version: "0.25.2",
    date: "2026-12-28",
    en: `- **You see when a key could no longer suggest something.** If you narrow what an API key may do, its earlier suggestions still wait for you. Those it could not make today are now marked "Key narrowed since", on the Suggestions page and on the page of a table or column. You decide about them as before.
- **A clear answer when a database is busy.** While a database is being imported or deleted, the access of a key that lists it cannot be changed. Hypatia used to wait half a minute and then show a general error. Now it waits about 5 seconds, names the database and asks you to try again. The same goes for creating a key.
- **To stop a key at once, revoke it.** That never waits for an import, and the message now says so.

**Before you update**
- Take a backup of the database first, as always. This update does not change the database's structure.
- Reload the Hypatia pages you have open after the update.`,
    pl: `- **Widać, że klucz nie mógłby już czegoś zaproponować.** Gdy zawęzisz dostęp klucza API, jego wcześniejsze propozycje nadal czekają na decyzję. Te, których dziś nie mógłby już złożyć, mają teraz oznaczenie „Dostęp klucza zawężono” na stronie „Propozycje” oraz na stronie tabeli lub kolumny. Decyzje podejmujesz jak dotąd.
- **Jasna odpowiedź, gdy baza jest zajęta.** Podczas importu lub usuwania bazy nie można zmienić dostępu klucza, który ma ją na liście. Dotąd Hypatia czekała pół minuty i pokazywała ogólny błąd. Teraz czeka około 5 sekund, podaje nazwę bazy i prosi o ponowienie próby. Tak samo działa tworzenie klucza.
- **Aby od razu zatrzymać klucz, unieważnij go.** Unieważnienie nigdy nie czeka na import, a komunikat teraz o tym mówi.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja nie zmienia struktury bazy danych.
- Po aktualizacji odśwież otwarte strony Hypatii.`,
  },
  {
    version: "0.25.1",
    date: "2026-12-28",
    en: `- **A very heavy query can no longer take all the disk space it wants.** In a large catalog, one extreme query could write several gigabytes of temporary files to the database's disk. Hypatia's database now stops such a query early.
- **You are told what to do about it.** Instead of a general error, the Query page says that the query needs too much disk space and asks you to narrow it down. "Results to check" does the same. Ordinary queries work as before.

**Before you update**
- Take a backup of the database first, as always. This update does not change the database's structure.
- The limit comes with the Docker Compose and Kubernetes files of this version and works once the database has been restarted with them. If you run PostgreSQL yourself, set the limit there: the README says how.`,
    pl: `- **Bardzo ciężkie zapytanie nie zajmie już dowolnie dużo miejsca na dysku.** W dużym katalogu jedno skrajne zapytanie mogło zapisać na dysku bazy danych kilka gigabajtów plików tymczasowych. Teraz baza danych Hypatii wcześnie przerywa takie zapytanie.
- **Wiadomo, co z tym zrobić.** Zamiast ogólnego błędu strona „Zapytania” informuje, że zapytanie wymaga zbyt wiele miejsca na dysku, i prosi o jego zawężenie. Podobnie działa strona „Wyniki do sprawdzenia”. Zwykłe zapytania działają jak dotąd.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja nie zmienia struktury bazy danych.
- Limit jest zapisany w plikach Docker Compose i Kubernetes tej wersji i działa po ponownym uruchomieniu bazy danych z tymi plikami. Jeśli używasz własnego serwera PostgreSQL, ustaw limit na nim: README podaje, jak to zrobić.`,
  },
  {
    version: "0.25.0",
    date: "2026-12-27",
    en: `- **Choose which databases an API key sees.** Give an agent all databases or only the ones you pick. It is told nothing of the others: they are missing from its lists, searches, queries and counts. Of links that lead into them it only learns how many there are.
- **Choose which databases an API key changes.** That can be everything it sees or only some of it. A key may, for example, read the whole catalog and describe just one database. To record where data comes from, it only needs to be allowed to change the database that receives the data.
- **Change a key without replacing it.** Under "Integration clients", press "Edit" to change the scope of a key and its databases. The agent keeps its key, and the change applies from its next request.

**Good to know**
- The keys you have now keep working as before: they see all databases, and what they may do stays the same.
- A database that a limited key creates by importing a schema is added to its lists by itself.
- A limited key still sees the whole lists of classifications and owners. If one of them is named after a system the key should not know of, the key can read that name. It also learns that a name is taken if it tries to create a database under the name of a hidden one.
- Suggestions a key made about a database that you hide from it later still wait for you. Only the key no longer sees them.
- In a query, compare classifications with a key in quotes, for example 'gdpr' IN c.classifications. Comparing them with another property no longer works, in saved queries either.

**Before you update**
- Take a backup of the database first, as always. This update changes the database's structure.
- If you ever go back to 0.24.1, revoke the limited keys first. The older version does not know the limits, so those keys would reach every database again.
- Reload the Hypatia pages you have open after the update.`,
    pl: `- **Wybierz, które bazy danych widzi klucz API.** Agent może widzieć wszystkie bazy albo tylko wskazane. O pozostałych niczego się nie dowie: nie ma ich na jego listach, w wynikach wyszukiwania i zapytań ani w liczbach. O powiązaniach, które do nich prowadzą, wie tylko tyle, ile ich jest.
- **Wybierz, które bazy danych zmienia klucz API.** Może to być wszystko, co widzi, albo tylko część. Klucz może na przykład czytać cały katalog, a opisywać tylko jedną bazę. Aby zapisać, skąd pochodzą dane, wystarczy, że może zmieniać bazę, do której one trafiają.
- **Zmieniaj uprawnienia klucza bez wymiany klucza.** Na stronie „Klienci integracyjni” naciśnij „Edytuj”, aby zmienić zakres klucza i jego bazy. Agent zachowuje swój klucz, a zmiana obowiązuje od następnego żądania.

**Warto wiedzieć**
- Obecne klucze działają jak dotąd: widzą wszystkie bazy i mogą robić to samo co wcześniej.
- Baza, którą klucz z ograniczeniami utworzy, importując schemat, sama trafia na jego listy.
- Klucz z ograniczeniami nadal widzi pełne listy klasyfikacji i właścicieli. Jeśli któraś pozycja nosi nazwę systemu, o którym klucz ma nie wiedzieć, może tę nazwę odczytać. Dowie się też, że nazwa jest zajęta, jeśli spróbuje utworzyć bazę pod nazwą ukrytej.
- Propozycje klucza dotyczące bazy, którą później przed nim ukryjesz, nadal czekają na decyzję. Tylko klucz już ich nie widzi.
- W zapytaniu porównuj klasyfikacje z kluczem w cudzysłowie, na przykład 'gdpr' IN c.classifications. Porównanie z inną właściwością już nie działa, także w zapisanych zapytaniach.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja zmienia strukturę bazy danych.
- Jeśli kiedyś wrócisz do wersji 0.24.1, najpierw unieważnij klucze z ograniczeniami. Starsza wersja nie zna ograniczeń, więc te klucze znów miałyby dostęp do wszystkich baz.
- Po aktualizacji odśwież otwarte strony Hypatii.`,
  },
  {
    version: "0.24.1",
    date: "2026-12-27",
    en: `- **Lineage and Graph open faster in large catalogs.** With hundreds of tables on the screen and very many links between them, opening them could take several seconds. It now takes about half that time or less. In a small catalog you will not notice a difference.

**Before you update**
- Take a backup of the database first, as always. This update does not change the database's structure.`,
    pl: `- **Pochodzenie i Graf otwierają się szybciej w dużych katalogach.** Gdy na ekranie były setki tabel i bardzo dużo powiązań między nimi, otwarcie mogło trwać kilka sekund. Teraz trwa mniej więcej połowę tego czasu albo krócej. W małym katalogu różnicy nie widać.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja nie zmienia struktury bazy danych.`,
  },
  {
    version: "0.24.0",
    date: "2026-12-27",
    en: `- **You undo only the decision you saw.** While you had a rejected suggestion open, a colleague may have reopened it and rejected it again for another reason. "Reopen" no longer undoes that newer rejection: Hypatia tells you about it, so that you can look at it first.
- **A decision that applies again is kept.** The same goes for "Clear the decision" in the list "No longer applies". If the decision has started to apply again since you opened the list, Hypatia keeps it and tells you where to take it back.
- **Connection tests and imports take turns.** A connection test no longer runs beside an import or another test. This keeps the server within its memory even while it imports a very large database.
- **Long names in confirmations.** A long name now wraps instead of being cut off, so you can see what you are confirming.

**Good to know**
- While an import runs, scheduled ones included, "Test connection" waits about five seconds and then asks you to try again later. An import can take up to ten minutes.
- An import that you start during a connection test waits for the test to end, a minute at most. A schema document waits about five seconds, and then you are asked to try again.

**Before you update**
- Take a backup of the database first, as always. This update does not change the database's structure.
- Reload the Hypatia pages you have open after the update. "Reopen" does not work on a page that was opened before it.`,
    pl: `- **Cofasz tylko tę decyzję, którą widzisz.** Gdy masz przed sobą odrzuconą propozycję, ktoś inny może ją w tym czasie ponownie otworzyć i odrzucić z innego powodu. „Otwórz ponownie” nie cofa już tego nowszego odrzucenia: Hypatia mówi o nim, aby można było najpierw je sprawdzić.
- **Decyzja, która znów jest aktualna, zostaje.** Podobnie działa „Usuń decyzję” w widoku „Decyzja nieaktualna”. Jeśli od otwarcia listy decyzja znów stała się aktualna, Hypatia ją zachowuje i mówi, gdzie można ją cofnąć.
- **Testy połączenia i importy działają po kolei.** Test połączenia nie działa już równocześnie z importem ani z innym testem. Dzięki temu serwerowi wystarcza pamięci nawet podczas importu bardzo dużej bazy danych.
- **Długie nazwy w oknach potwierdzenia.** Długa nazwa zawija się teraz, zamiast się ucinać, więc widać, co potwierdzasz.

**Warto wiedzieć**
- Gdy trwa import, także zaplanowany, „Testuj połączenie” czeka około pięciu sekund, a potem Hypatia prosi o ponowną próbę później. Import może trwać do dziesięciu minut.
- Import uruchomiony podczas testu połączenia czeka na koniec testu, najwyżej minutę. Dokument schematu czeka około pięciu sekund, a potem Hypatia prosi o ponowną próbę.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja nie zmienia struktury bazy danych.
- Po aktualizacji odśwież otwarte strony Hypatii. Na stronie otwartej przed aktualizacją „Otwórz ponownie” nie zadziała.`,
  },
  {
    version: "0.23.0",
    date: "2026-12-27",
    en: `- **What to check, on the column itself.** The page of a column shows which classifications of its sources are still to check and what somebody has already decided. Give the column the classification, say that it does not need it, or take a decision back, right there.
- **Decisions that no longer apply.** The page "Results to check" has a third list, "No longer applies". It shows each decision that changes nothing any more and says why, for example because the column has the classification now or is no longer made from that source. Clear a decision you do not need. If you keep it and things change back, it applies again.
- **Only the paths worth a look.** On the list of paths, the switch "Only with something to check" leaves only those. It looks at the paths on the list and says how many there are.
- **Reopen a rejected suggestion.** Rejected one by mistake? Press "Reopen" and it waits for a decision again.
- **Agents can take back their own suggestions.** An agent that notices its mistake can withdraw what it suggested while that still waits. It cannot withdraw what a person has already approved or rejected, nor what another key suggested.

**Good to know**
- Reopening a suggestion removes the reason for its rejection, and clearing a decision removes the reason written for it.
- A suggestion that an agent took back leaves the list. If the agent suggests the same again, it counts as a new one.

**Before you update**
- Take a backup of the database first, as always. This update does not change the database's structure.`,
    pl: `- **Co sprawdzić, na stronie samej kolumny.** Strona kolumny pokazuje, które klasyfikacje jej źródeł są jeszcze do sprawdzenia i o czym ktoś już zdecydował. Od razu tam nadaj kolumnie klasyfikację, wskaż, że jej nie potrzebuje, albo cofnij decyzję.
- **Nieaktualne decyzje.** Strona „Wyniki do sprawdzenia” ma trzeci widok, „Decyzja nieaktualna”. Pokazuje każdą decyzję, która nic już nie zmienia, i mówi dlaczego, na przykład dlatego, że kolumna ma już tę klasyfikację albo nie powstaje już z tego źródła. Usuń decyzję, której nie potrzebujesz. Jeśli ją zostawisz, a sytuacja się odwróci, decyzja znów zacznie działać.
- **Tylko ścieżki, do których warto zajrzeć.** Na liście ścieżek przełącznik „Tylko z czymś do sprawdzenia” zostawia tylko takie. Obejmuje ścieżki z listy i mówi, ile ich jest.
- **Otwórz ponownie odrzuconą propozycję.** Ktoś odrzucił ją przez pomyłkę? Naciśnij „Otwórz ponownie”, a znów będzie czekać na decyzję.
- **Agenci mogą wycofać własne propozycje.** Agent, który zauważy swój błąd, może wycofać swoją propozycję, dopóki czeka ona na decyzję. Nie może wycofać tego, co ktoś już zatwierdził lub odrzucił, ani tego, co zgłoszono innym kluczem.

**Warto wiedzieć**
- Ponowne otwarcie propozycji usuwa powód jej odrzucenia, a usunięcie decyzji usuwa zapisane przy niej uzasadnienie.
- Propozycja wycofana przez agenta znika z listy. Jeśli agent zgłosi to samo ponownie, liczy się to jako nowa propozycja.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja nie zmienia struktury bazy danych.`,
  },
  {
    version: "0.22.0",
    date: "2026-12-27",
    en: `- **Settle several results at once.** On the page "Results to check", tick the rows you see and mark them all, or say that they do not need the classification, with one reason for all of them if you like. Only rows on the screen can be ticked: a row that has gone from your screen is no longer ticked.
- **Find a column as the start or the end of a path.** From and To on the Lineage screen now find columns as well as tables. Type two letters or more of the column's own name.
- **Notes in an opened path.** Open a row of the paths and each step shows the notes that people and agents wrote on its links.
- **The colouring is remembered.** The Lineage picture opens with the colouring you chose last. A link that somebody sends you shows its own and leaves yours alone.

**Good to know**
- Hypatia now reads at most four pictures of the lineage at the same time, two for one person. Another waits a few seconds, and if there is still no room, you are asked to try again. This keeps very large pictures from using up the server's memory, and in everyday work you will not notice it.

**Before you update**
- Take a backup of the database first, as always. This update does not change the database's structure.`,
    pl: `- **Rozstrzygnij kilka wyników naraz.** Na stronie „Wyniki do sprawdzenia” zaznacz widoczne wiersze i nadaj wszystkim klasyfikację albo wskaż, że jej nie potrzebują, z jednym wspólnym uzasadnieniem, jeśli chcesz. Zaznaczyć można tylko wiersze widoczne na ekranie: wiersz, który z niego zniknie, przestaje być zaznaczony.
- **Znajdź kolumnę jako początek albo koniec ścieżki.** Pola „Skąd” i „Dokąd” na ekranie pochodzenia znajdują teraz także kolumny, a nie tylko tabele. Wpisz co najmniej dwie litery nazwy samej kolumny.
- **Notatki w otwartej ścieżce.** Otwórz wiersz na liście ścieżek, a każdy krok pokaże notatki, które ludzie i agenci dodali do jego powiązań.
- **Hypatia pamięta kolorowanie.** Rysunek pochodzenia otwiera się z kolorowaniem wybranym ostatnio. Link, który ktoś Ci wyśle, pokazuje własne i nie zmienia Twojego.

**Warto wiedzieć**
- Hypatia odczytuje teraz naraz najwyżej cztery rysunki pochodzenia, w tym najwyżej dwa dla jednej osoby. Kolejny czeka kilka sekund, a jeśli nadal nie ma miejsca, Hypatia prosi o ponowną próbę. Dzięki temu bardzo duże rysunki nie zużyją całej pamięci serwera, a na co dzień tego nie zauważysz.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja nie zmienia struktury bazy danych.`,
  },
  {
    version: "0.21.0",
    date: "2026-12-27",
    en: `- **Results to check, for the whole catalog.** A new page in the menu lists the columns that are made from data with a classification and do not have it themselves, for example a report column made from an e-mail address marked GDPR. Narrow the list by classification or by database, and go from each row to its place in the picture.
- **Mark a result with one press.** On the list and on the Lineage picture, a button gives the result the classification of its source. The picture stays where you were.
- **Say that a result does not need it.** A column made from marked data may hold nothing that calls for the classification. Whether that is so is for you to judge: say it, with a reason if you like, and the column leaves the list. Your decision covers that one source: when the column is later made from another marked one, it is listed again. Anybody can take a decision back, and the history of the column shows both.
- **Paths say where to look.** The list of paths on the Lineage screen has a column "To check", and an opened row shows at which step.

**Good to know**
- A result that only aggregates, such as a count or a total, is not listed, nor is a flow that names no columns.
- Anybody who is signed in can mark, decide and take back. Agents can neither see nor make these decisions.
- Do not write data into a reason. It is shown with the decision and appears in no history and no log.

**Before you update**
- Take a backup of the database first, as always. This update adds one table to the database and changes nothing that is there.`,
    pl: `- **Wyniki do sprawdzenia w całym katalogu.** Nowa strona w menu pokazuje kolumny, które powstają z danych z klasyfikacją, a same jej nie mają, na przykład kolumnę raportu wyliczoną z adresu e-mail z klasyfikacją RODO. Zawęź listę do klasyfikacji albo bazy danych i przejdź z wiersza do miejsca na rysunku.
- **Oznacz wynik jednym naciśnięciem.** Na liście i na rysunku pochodzenia przycisk nadaje wynikowi klasyfikację jego źródła. Rysunek zostaje tam, gdzie patrzysz.
- **Powiedz, że wynik jej nie potrzebuje.** Kolumna, która powstaje z oznaczonych danych, może nie zawierać niczego, co wymagałoby klasyfikacji. Ocena należy do Ciebie: wskaż to, z uzasadnieniem lub bez, a kolumna zniknie z listy. Decyzja dotyczy tylko tego jednego źródła: gdy kolumna zacznie powstawać także z innej oznaczonej kolumny, znów trafi na listę. Każdy może cofnąć decyzję, a historia kolumny pokazuje jedno i drugie.
- **Ścieżki mówią, gdzie zajrzeć.** Lista ścieżek na ekranie pochodzenia ma kolumnę „Do sprawdzenia”, a otwarty wiersz pokazuje, na którym kroku.

**Warto wiedzieć**
- Na listę nie trafia wynik, który jest tylko agregacją, na przykład liczbą albo sumą, ani przepływ bez wskazanych kolumn.
- Oznaczać, decydować i cofać decyzje może każda zalogowana osoba. Agenci nie widzą tych decyzji i nie mogą ich podejmować.
- Nie wpisuj danych w uzasadnieniu. Widać je przy decyzji i nie trafia do historii ani do logów.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja dodaje do bazy jedną tabelę i nie zmienia niczego, co już w niej jest.`,
  },
  {
    version: "0.20.1",
    date: "2026-12-26",
    en: `- **Newer building blocks, nothing new to learn.** This release updates the libraries Hypatia is built on, among them the web server, the database access and the interface, and the system packages and the PostgreSQL image it runs with. Everything looks and works as before.

**Before you update**
- Take a backup of the database first, as always. This update does not change the database's structure. PostgreSQL stays at version 18.7; its container is replaced, so Hypatia is away for a moment.`,
    pl: `- **Nowsze składniki, nic nowego do nauki.** To wydanie aktualizuje biblioteki, na których stoi Hypatia, między innymi serwer WWW, dostęp do bazy danych i interfejs, a także pakiety systemowe i obraz PostgreSQL, z którymi działa. Wszystko wygląda i działa jak dotąd.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja nie zmienia struktury bazy danych. PostgreSQL pozostaje w wersji 18.7; jego kontener jest wymieniany, więc przez chwilę Hypatia nie odpowiada.`,
  },
  {
    version: "0.20.0",
    date: "2026-12-23",
    en: `- **Go on from one table of the Lineage picture.** With a table in focus, a box shows at its left or right edge how many of its sources or results are not on the picture (+3). Press the number, or the button in the table's panel, and only that table goes one step further: nothing else opens. Press − to hide them again.
- **The picture stays where you were.** What you were looking at stays in sight, and the view widens only as far as it takes to show what was added.
- **A lit path goes on the same way.** Where the path of a column leaves the picture, its line offers to show the sources or results of that one table.

**Good to know**
- What you opened is part of the address, so a copied link shows the same picture. It is not remembered, and another focus starts without it.
- At most 10 tables can be opened like this on each side, and a picture still holds at most 500 tables.

**Before you update**
- Take a backup of the database first, as always. This update does not change the database's structure.`,
    pl: `- **Idź dalej od jednej tabeli na rysunku pochodzenia.** Gdy tabela ma fokus, ramka pokazuje przy lewej albo prawej krawędzi, ilu jej źródeł albo wyników nie ma na rysunku (+3). Naciśnij tę liczbę albo przycisk w panelu tabeli, a tylko ta tabela pójdzie o krok dalej: nic innego się nie otworzy. Naciśnij −, aby znów je ukryć.
- **Rysunek zostaje tam, gdzie patrzysz.** To, na co patrzysz, zostaje w polu widzenia, a widok poszerza się tylko o tyle, ile trzeba, aby pokazać to, co doszło.
- **Podświetlona ścieżka idzie dalej tak samo.** Tam, gdzie ścieżka kolumny wychodzi poza rysunek, jej wiersz proponuje pokazanie źródeł albo wyników tej jednej tabeli.

**Warto wiedzieć**
- To, co otworzysz, jest częścią adresu, więc skopiowany link pokazuje ten sam rysunek. Nie zapamiętujemy tego, a inny fokus zaczyna bez tego.
- W ten sposób można otworzyć najwyżej 10 tabel z każdej strony, a rysunek nadal mieści najwyżej 500 tabel.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja nie zmienia struktury bazy danych.`,
  },
  {
    version: "0.19.1",
    date: "2026-12-23",
    en: `- **Imports take turns.** Hypatia now reads and applies one schema import at a time. An import that starts while another is running waits for it and shows as Running. Two very large databases imported at the same moment could run the server out of memory; now the second one finishes a little later.

**Good to know**
- While an import is running, an import from a document waits up to five seconds for it. If the running import takes longer, Hypatia says it is busy and asks you to try again; an agent's \`import_schema\` gets the same answer, and a new database is not created until the import has its turn.

**Before you update**
- Take a backup of the database first, as always. This update does not change the database's structure.`,
    pl: `- **Importy po kolei.** Hypatia czyta i zapisuje teraz jeden import schematu naraz. Import rozpoczęty w trakcie innego czeka na niego i ma stan „W toku”. Dwie bardzo duże bazy danych importowane w tej samej chwili mogły wyczerpać pamięć serwera; teraz drugi import kończy się trochę później.

**Warto wiedzieć**
- Gdy trwa import, import z dokumentu czeka na niego do pięciu sekund. Jeśli trwający import potrwa dłużej, Hypatia informuje, że jest zajęta, i prosi o ponowienie próby; agent wywołujący \`import_schema\` dostaje tę samą odpowiedź, a nowa baza danych powstaje dopiero wtedy, gdy przyjdzie kolej na jej import.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja nie zmienia struktury bazy danych.`,
  },
  {
    version: "0.19.0",
    date: "2026-12-23",
    en: `- **Colours on the Lineage picture.** Choose a colouring above the picture: by what happens to the data (copied, transformed, aggregated), by owner, or by one classification. Each has a legend, and nothing is told by colour alone.
- **Results that lack a classification.** Choose a classification to see where its data goes. A column made from marked data that is not marked itself is listed as a result to check, with a link to its page.

**Good to know**
- The check is a hint, not a verdict. It looks at one link between two columns at a time, and leaves out results that are only aggregated and flows that name no columns.
- The colouring is part of the address, so a copied link shows it. It is not remembered.

**Before you update**
- Take a backup of the database first, as always. This update does not change the database's structure.`,
    pl: `- **Kolory na rysunku pochodzenia.** Wybierz kolorowanie nad rysunkiem: według tego, co dzieje się z danymi (kopia, przekształcenie, agregacja), według właściciela albo jednej klasyfikacji. Każde ma legendę i niczego nie mówi samym kolorem.
- **Wyniki bez klasyfikacji.** Wybierz klasyfikację, aby zobaczyć, dokąd trafiają jej dane. Kolumna, która powstaje z oznaczonych danych, a sama nie jest oznaczona, trafia na listę wyników do sprawdzenia, z linkiem do jej strony.

**Warto wiedzieć**
- To podpowiedź, nie werdykt. Sprawdzamy po jednym powiązaniu między dwiema kolumnami, bez wyników, które są tylko agregacją, i bez przepływów, które nie wskazują kolumn.
- Kolorowanie jest częścią adresu, więc skopiowany link je pokazuje. Nie zapamiętujemy go.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja nie zmienia struktury bazy danych.`,
  },
  {
    version: "0.18.0",
    date: "2026-12-23",
    en: `- **Paths, a list beside the picture.** Lineage now has two views: the picture and Paths, a list of where data starts and where it ends up. Each row says from where to where, in how many steps, what happens to the data on the way and whether it crosses databases.
- **Ask from either end.** Choose From to see every place a table's data ends up, To to see everything that feeds it, or both to see every way from the one to the other. Both fields search the tables of the whole catalog.
- **Tables or columns.** The list follows tables or single columns. The page of a table or a column has "Where the data ends up", and so has a table's panel in the picture.
- **Open a row** to read every step, and to show the path in the picture.

**Good to know**
- Where two ends are joined in several ways, the row shows the shortest and says how many there are; choose both ends to list them all, with what each goes through. A path has at most 10 steps and the list at most 500 rows, and the list says so when it leaves something out.

**Before you update**
- Take a backup of the database first, as always. This update does not change the database's structure.`,
    pl: `- **Ścieżki: lista obok rysunku.** Pochodzenie ma teraz dwa widoki: rysunek i Ścieżki, czyli listę tego, gdzie dane się zaczynają i dokąd trafiają. Każdy wiersz mówi, skąd i dokąd, w ilu krokach, co dzieje się z danymi po drodze i czy przechodzą między bazami danych.
- **Pytaj z dowolnego końca.** Wybierz Skąd, aby zobaczyć wszystkie miejsca, do których trafiają dane tabeli, Dokąd, aby zobaczyć wszystko, co ją zasila, albo oba, aby zobaczyć każdą drogę z jednego do drugiego. Oba pola szukają wśród tabel całego katalogu.
- **Tabele albo kolumny.** Lista idzie za tabelami albo za pojedynczymi kolumnami. Strona tabeli i strona kolumny mają przycisk „Dokąd trafiają dane”, a panel tabeli na rysunku też.
- **Otwórz wiersz**, aby przeczytać każdy krok i pokazać ścieżkę na rysunku.

**Warto wiedzieć**
- Gdy dwa końce łączy kilka dróg, wiersz pokazuje najkrótszą i mówi, ile ich jest; wybierz oba końce, aby zobaczyć wszystkie i to, przez co prowadzą. Ścieżka ma najwyżej 10 kroków, a lista najwyżej 500 wierszy, i lista mówi, gdy coś pomija.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja nie zmienia struktury bazy danych.`,
  },
  {
    version: "0.17.0",
    date: "2026-12-23",
    en: `- **Lineage, a screen of its own.** Beside the Graph there is now Lineage: where data comes from and where it goes. It opens with every flow of the catalog, across databases, drawn from source to result, and lists the tables where flows start and where they end.
- **A table in focus.** Pick a table to see what it is derived from on the left and what it feeds on the right, with a number of steps for each side.
- **The path of a column.** Tables show the columns that take part. A click on a column lights up its whole path in both directions, and the page says so when the path goes on beyond what is shown.
- **What a line means.** A click on a line says what happens to the data, who says so, and the note. The same flows are also there as a list, for the keyboard and screen readers.
- **Links to it.** The page of a table or a column has "Show lineage", and the address holds what you see, so "Copy link" shares it.

**Good to know**
- Lineage comes from the views of a database, from a schema document, or from links people add. What an application's own code copies between tables is not in the database, so it is missing until somebody adds it.

**Before you update**
- Take a backup of the database first, as always. This update does not change the database's structure.`,
    pl: `- **Pochodzenie na własnym ekranie.** Obok Grafu jest teraz Pochodzenie: skąd dane pochodzą i dokąd trafiają. Ekran otwiera się ze wszystkimi przepływami katalogu, także między bazami danych, rysowanymi od źródła do wyniku, i wymienia tabele, w których przepływy się zaczynają i kończą.
- **Tabela w fokusie.** Po wybraniu tabeli po lewej widać, z czego pochodzi, a po prawej, co zasila, z osobną liczbą kroków dla każdej strony.
- **Ścieżka kolumny.** Tabele pokazują kolumny, które biorą udział w przepływach. Kliknięcie kolumny podświetla całą jej ścieżkę w obu kierunkach, a strona informuje, gdy ścieżka biegnie dalej, poza to, co widać.
- **Co znaczy linia.** Kliknięcie linii mówi, co dzieje się z danymi, kto tak twierdzi, i pokazuje notatkę. Te same przepływy są też dostępne jako lista, dla klawiatury i czytników ekranu.
- **Linki.** Strona tabeli i kolumny ma „Pokaż pochodzenie”, a adres zawiera to, co widać, więc „Kopiuj link” pozwala to udostępnić.

**Warto wiedzieć**
- Pochodzenie bierze się z widoków bazy danych, z dokumentu schematu albo z powiązań dodanych przez ludzi. Tego, co między tabelami kopiuje kod samej aplikacji, baza danych nie zna, więc brakuje tego, dopóki ktoś tego nie doda.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja nie zmienia struktury bazy danych.`,
  },
  {
    version: "0.16.0",
    date: "2026-12-22",
    en: `- **Relationship types at hand on the graph.** Reference, Lineage and Duplicate are now three toggles above the graph, each with the line it is drawn with: click one to hide or show it. "Only linked" stands beside them. Before, both were at the end of the closed Filters panel. Links you have already shared and the choices Hypatia remembers keep working.
- **Hidden means hidden.** Hiding a type now also hides the suggested links of that type.
- **Clearer while focused.** When the graph is focused on one asset, the note in the Filters panel now says that the types above the graph still apply, and "Only linked" says why it has no effect there.

**Before you update**
- Take a backup of the database first, as always. This update does not change the database's structure.`,
    pl: `- **Rodzaje powiązań pod ręką na grafie.** Referencja, Pochodzenie i Duplikat to teraz trzy przełączniki nad grafem, każdy z linią, jaką jest rysowany: kliknięcie ukrywa lub pokazuje dany rodzaj. Obok nich jest „Tylko powiązane”. Wcześniej oba ustawienia były na końcu zamkniętego panelu Filtry. Udostępnione już linki i wybory zapamiętane przez Hypatię działają jak dotąd.
- **Ukryte znaczy ukryte.** Ukrycie rodzaju ukrywa teraz także sugerowane powiązania tego rodzaju.
- **Jaśniej przy fokusie.** Gdy graf ma fokus na jednym zasobie, notatka w panelu Filtry mówi teraz, że rodzaje nad grafem nadal działają, a „Tylko powiązane” wyjaśnia, dlaczego nic tam nie zmienia.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja nie zmienia struktury bazy danych.`,
  },
  {
    version: "0.15.0",
    date: "2026-12-22",
    en: `- **Faster imports of PostgreSQL databases with many views.** Hypatia now reads the definitions of views in a few large batches instead of three at a time: a database with 1,500 views is read in about a third of the time. Which columns of a view come from which tables is found exactly as before.

**Before you update**
- Take a backup of the database first, as always. This update does not change the database's structure.`,
    pl: `- **Szybsze importy baz PostgreSQL z wieloma widokami.** Hypatia czyta teraz definicje widoków w kilku dużych porcjach zamiast po trzy naraz: bazę z 1500 widokami czyta w mniej więcej jednej trzeciej dotychczasowego czasu. To, z których tabel pochodzą kolumny widoku, ustala dokładnie tak jak wcześniej.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja nie zmienia struktury bazy danych.`,
  },
  {
    version: "0.14.0",
    date: "2026-12-22",
    en: `- **Safer against a hostile PostgreSQL server.** A server that only pretends to be PostgreSQL can no longer make Hypatia run out of memory, keep it busy for minutes, or leave names of its choosing in the database driver. Hypatia now reads every value itself and stops at the first answer that PostgreSQL would never give. A connection test or import of such a server ends with a new, clear message: "The server answered in a way PostgreSQL does not."
- **Large imports need less memory.** An import that changes many comments at once now writes its history in small pieces: a re-import of 96,000 columns with every comment changed needs about half the memory it did.
- **Connection tests wait their turn.** A connection test now counts as one of the two imports that may run at once. When two are already running it waits a few seconds and then says so: "Two schema imports or connection tests are already running."
- **More versions tested.** Every MySQL and MariaDB version still supported (MySQL 8.4, 9.7 and 26.10, MariaDB 10.11 to 13.1) is now tested on each change, and PostgreSQL 13 to 18 for the statements Hypatia sends.

**Before you update**
- Take a backup of the database first, as always. This update does not change the database's structure.`,
    pl: `- **Większa odporność na wrogi serwer PostgreSQL.** Serwer, który tylko udaje PostgreSQL, nie może już wyczerpać pamięci Hypatii, zająć jej na kilka minut ani zostawić w sterowniku bazy danych wybranych przez siebie nazw. Hypatia sama odczytuje teraz każdą wartość i przerywa przy pierwszej odpowiedzi, jakiej PostgreSQL nigdy by nie dał. Test połączenia lub import takiego serwera kończy się nowym, jasnym komunikatem: „Serwer odpowiedział w sposób, w jaki nie odpowiada PostgreSQL”.
- **Duże importy potrzebują mniej pamięci.** Import, który zmienia wiele komentarzy naraz, zapisuje teraz historię małymi częściami: ponowny import 96 000 kolumn ze zmienionym każdym komentarzem potrzebuje mniej więcej połowy dotychczasowej pamięci.
- **Testy połączenia czekają na swoją kolej.** Test połączenia liczy się teraz jako jeden z dwóch importów, które mogą działać naraz. Gdy dwa już trwają, czeka kilka sekund, a potem o tym informuje: „Trwają już dwa importy schematów lub testy połączenia”.
- **Więcej testowanych wersji.** Przy każdej zmianie testowane są wszystkie wspierane wersje MySQL i MariaDB (MySQL 8.4, 9.7 i 26.10, MariaDB od 10.11 do 13.1), a polecenia wysyłane przez Hypatię także na PostgreSQL od 13 do 18.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja nie zmienia struktury bazy danych.`,
  },
  {
    version: "0.13.0",
    date: "2026-12-22",
    en: `- **Certificate notices once.** When a mail server takes the notice about an expiring certificate but answers too late, Hypatia no longer sends it again with the next import. A notice that certainly did not leave is still tried again.
- **MySQL and MariaDB hosts that TLS cannot name.** A host name with an underscore (or another form the driver cannot use in the TLS handshake) now gives a clear TLS error that says what to change, instead of a plain failure, and no connection is left open.
- **Redis guesses stay guesses.** When a scan stops at its limit, only key patterns that an import from the server itself found keep their words; patterns entered from a document do not, so they cannot reveal whether such keys exist.

**Before you update**
- Take a backup of the database first, as always. This update does not change the database's structure.`,
    pl: `- **Powiadomienia o certyfikatach tylko raz.** Gdy serwer pocztowy przyjmuje powiadomienie o wygasającym certyfikacie, ale odpowiada za późno, Hypatia nie wysyła go już ponownie przy następnym imporcie. Powiadomienie, które na pewno nie wyszło, nadal jest ponawiane.
- **Hosty MySQL i MariaDB, których TLS nie umie nazwać.** Nazwa hosta z podkreśleniem (lub w innej postaci, której sterownik nie może użyć w uzgadnianiu TLS) daje teraz jasny błąd TLS z informacją, co zmienić, zamiast zwykłego niepowodzenia, i żadne połączenie nie zostaje otwarte.
- **Domysły w Redisie pozostają domysłami.** Gdy skanowanie zatrzyma się na limicie, słowa zachowują tylko wzorce kluczy znalezione przez import z samego serwera; wzorce wprowadzone z dokumentu ich nie zachowują, więc nie mogą zdradzić, czy takie klucze istnieją.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja nie zmienia struktury bazy danych.`,
  },
  {
    version: "0.12.0",
    date: "2026-12-22",
    en: `- **Redis without a password.** You can now catalogue a Redis that has no password: switch on "This Redis has no password" in its connection. Nothing secret is sent, so it needs neither a checked certificate nor your permission to send a password to an unchecked server. A password field left empty still does not count; an edit never removes a stored password unless you switch this on, and removing one is recorded.
- **Clearer answers from Redis.** A connection test now says when the server asks for a password that the connection does not have (and that it may be another server in its place), or when a password was given to a server that has none. The second is shown to administrators only.
- **Steadier builds.** The container image is built with the downloads the build machine already has, so a download that fails now and then no longer breaks a release.

**Before you update**
- Take a backup of the database first, as always. This update does not change the database's structure.`,
    pl: `- **Redis bez hasła.** Możesz teraz skatalogować Redis, który nie ma hasła: włącz w jego połączeniu „Ten Redis nie ma hasła”. Nic tajnego nie jest wysyłane, więc nie trzeba ani sprawdzonego certyfikatu, ani Twojej zgody na wysłanie hasła do niesprawdzonego serwera. Puste pole hasła nadal się nie liczy; edycja nigdy nie usuwa zapisanego hasła, dopóki tego nie włączysz, a usunięcie hasła jest zapisywane w historii zdarzeń.
- **Jaśniejsze odpowiedzi Redisa.** Test połączenia mówi teraz, kiedy serwer prosi o hasło, którego połączenie nie ma (i że w jego miejscu może być inny serwer), albo kiedy podano hasło serwerowi, który go nie ma. To drugie widzą tylko administratorzy/administratorki.
- **Stabilniejsze budowanie.** Obraz kontenera powstaje z pobranymi już plikami maszyny budującej, więc pobieranie, które czasem się nie udaje, nie psuje już wydania.

**Przed aktualizacją**
- Jak zawsze najpierw zrób kopię zapasową bazy danych. Ta aktualizacja nie zmienia struktury bazy danych.`,
  },
  {
    version: "0.11.0",
    date: "2026-12-21",
    en: `- **Agents suggest owners.** An agent can now propose the team that answers for a database, schema or table, also where one is already set. You approve it on the Suggestions page like any other suggestion, which shows the change as "From A to B", or pick another owner before approving. A key that may write without approval sets it at once. If a suggested owner is deleted before anyone decides, the suggestion can no longer be approved.
- **Suggested links on the graph.** Turn on "Show suggested links" on the graph to see the links agents suggested, drawn in their own style: a suggested removal marks the line it would remove. The graph does not move when you switch them on. Click a line, or use the list below the graph, to open exactly the suggestions behind it and decide there. The switch is off until you turn it on, and Hypatia remembers your choice.

**Before you update**
- Take a backup of the database first. The update adds the suggested owner to the suggestions, which takes a moment only.`,
    pl: `- **Agenci proponują właścicieli.** Agent może teraz zaproponować zespół odpowiedzialny za bazę danych, schemat lub tabelę, także tam, gdzie jakiś już jest. Zatwierdzasz to na stronie Propozycje jak każdą inną propozycję. Zmiana jest pokazana jako „Zmiana: A → B”, a przed zatwierdzeniem możesz wybrać innego właściciela. Klucz z prawem zapisu bez zatwierdzenia ustawia właściciela od razu. Jeśli proponowany właściciel zostanie usunięty, zanim ktoś zdecyduje, propozycji nie da się już zatwierdzić.
- **Proponowane powiązania na grafie.** Włącz „Pokaż proponowane powiązania” na grafie, aby zobaczyć powiązania zaproponowane przez agentów, narysowane własnym stylem: proponowane usunięcie oznacza linię, którą by usunęło. Po włączeniu graf się nie przesuwa. Kliknij linię albo skorzystaj z listy pod grafem, aby otworzyć dokładnie stojące za nią propozycje i tam zdecydować. Przełącznik jest wyłączony, dopóki go nie włączysz, a Hypatia pamięta Twój wybór.

**Przed aktualizacją**
- Najpierw zrób kopię zapasową bazy danych. Aktualizacja dodaje do propozycji proponowanego właściciela, co trwa tylko chwilę.`,
  },
  {
    version: "0.10.0",
    date: "2026-12-21",
    en: `- **Views you can share.** The filters and the sort order of Tables, Columns, Graph, Suggestions, Duplicates and Explorer are now part of the page's address. Bookmark a view, or send it with the new "Copy link" button. Whoever opens it signs in as usual and sees the same filters.
- **Your own filters stay yours.** Opening a link does not change the filters Hypatia remembers for you, until you change one yourself. If a part of a link no longer applies, such as a database that was removed, the page leaves it out and says so.
- **Links that open in a new tab.** The tiles on the overview, the "3 suggested" badges and the links to suggestions are now ordinary addresses too.
- **Filter by links to Toadie.** Tables, Columns and Graph can show what is the same as something in Toadie, what is used by something there, or what has no link at all. A link on a database or schema counts for everything below it. The filter appears where Hypatia knows the address of your Toadie.
- **Links to Toadie in queries.** For example, \`MATCH (t:Table) WHERE 'service checkout' IN t.toadieUsedBy RETURN t\` finds the tables the checkout service uses. Agents can ask this too, but they cannot add or remove a link.

**Before you update**
- Take a backup first, as always. This update does not change the database.`,
    pl: `- **Widoki, które można udostępnić.** Filtry i kolejność sortowania na stronach Tabele, Kolumny, Graf, Propozycje, Duplikaty i Eksplorator są teraz częścią adresu strony. Dodaj widok do zakładek albo wyślij go nowym przyciskiem „Kopiuj link”. Kto go otworzy, loguje się jak zwykle i widzi te same filtry.
- **Twoje filtry pozostają Twoje.** Otwarcie linku nie zmienia filtrów, które Hypatia dla Ciebie pamięta, dopóki sam/a któregoś nie zmienisz. Jeśli część linku już nie obowiązuje, na przykład baza danych została usunięta, strona ją pomija i o tym mówi.
- **Linki, które otwierają się w nowej karcie.** Kafelki na stronie głównej, plakietki z liczbą propozycji i linki do propozycji są teraz także zwykłymi adresami.
- **Filtr odniesień do Toadie.** Tabele, Kolumny i Graf mogą pokazać to, co jest tym samym co coś w Toadie, to, czego coś tam używa, albo to, co nie ma żadnego odniesienia. Odniesienie na bazie danych lub schemacie dotyczy też wszystkiego poniżej. Filtr pojawia się tam, gdzie Hypatia zna adres Waszego Toadie.
- **Odniesienia do Toadie w zapytaniach.** Na przykład \`MATCH (t:Table) WHERE 'service checkout' IN t.toadieUsedBy RETURN t\` znajduje tabele, których używa usługa checkout. Agenci też mogą o to pytać, ale nie mogą dodać ani usunąć odniesienia.

**Przed aktualizacją**
- Jak zawsze, najpierw zrób kopię zapasową. Ta aktualizacja nie zmienia bazy danych.`,
  },
  {
    version: "0.9.0",
    date: "2026-12-21",
    en: `- **Decide everything the filters find.** On the Suggestions page, "Decide all found" approves or rejects every suggestion the filters on screen find, up to 2,000 at a time. A dialog first counts them and says how many need a closer look, which an approval leaves waiting, and how many long texts nobody has opened. You can stop a long run between batches.
- **Suggestions on the lists.** Tables and Columns mark what agents have suggested something about with a badge such as "3 suggested", which leads to exactly those suggestions. A new filter shows only what has suggestions waiting. What was suggested still appears only on the Suggestions page and on the page of the asset itself.
- **An email that says what waits.** Switch it on for yourself at the bottom of the Suggestions page; it is off until you do. It comes at most once a day, only when something new has been waiting for an hour, and gives numbers per database, never the suggested text.
- **From a key to its suggestions.** Every integration key, revoked ones included, now links to the suggestions it left waiting.

**Before you update**
- Take a backup of the database first. The update adds the email choice to the accounts, which takes a moment only.`,
    pl: `- **Rozstrzyganie wszystkiego, co znajdą filtry.** Na stronie Propozycje przycisk „Rozstrzygnij wszystkie znalezione” zatwierdza lub odrzuca każdą propozycję, którą znajdują filtry na ekranie, najwyżej 2000 naraz. Okno najpierw je liczy i mówi, ile wymaga uważniejszego spojrzenia (te po zatwierdzeniu nadal czekają) oraz ilu długich tekstów nikt nie otworzył. Długie uruchomienie można zatrzymać między partiami.
- **Propozycje na listach.** Tabele i Kolumny oznaczają to, o czym agenci coś zaproponowali, plakietką z liczbą propozycji, która prowadzi dokładnie do nich. Nowy filtr pokazuje tylko to, na co czekają propozycje. Ich treść nadal widać wyłącznie na stronie Propozycje i na stronie samego zasobu.
- **E-mail o tym, co czeka.** Włączasz go dla siebie na dole strony Propozycje; do tego czasu jest wyłączony. Przychodzi najwyżej raz na dobę, tylko gdy coś nowego czeka od godziny, i podaje liczby dla poszczególnych baz danych, nigdy treść propozycji.
- **Od klucza do jego propozycji.** Każdy klucz integracyjny, także unieważniony, prowadzi teraz do propozycji, które po nim czekają.

**Przed aktualizacją**
- Najpierw zrób kopię zapasową bazy danych. Aktualizacja dodaje do kont wybór dotyczący e-maila, co trwa tylko chwilę.`,
  },
  {
    version: "0.8.0",
    date: "2026-12-18",
    en: `- **The certificate a server presents.** Testing a connection now shows the certificates the server sent, who they were issued to, who issued them and when they run out. When the test failed because of a certificate, "Trust this certificate" opens the connection form with that certificate filled in; nothing changes until you save.
- **A warning before a certificate runs out.** For administrators, the list of databases marks a trusted certificate that expires within 30 days, and whoever scheduled the imports of that database gets one mail about it.
- **Faster search.** Searching by name and the Duplicates page are many times faster in a large catalog.
- **A telemetry panel for administrators.** Memory, requests, imports and the size of the catalog over time, from the user menu.
- **One damaged row breaks nothing.** A row changed by hand in Hypatia's own database so that it can no longer be read no longer breaks a list, search, the graph or a query. It is simply left out.
- **Safer imports from PostgreSQL.** A server cannot overwhelm Hypatia with notices or oversized messages; such an import stops with an error.
- **Signing out with single sign-on** now always signs you out at the identity provider too, even while a page is still loading.
- **Kubernetes:** network policies let only Hypatia reach its PostgreSQL, and only the ingress reach Hypatia.

**Before you update**
- Take a backup of the database first. The update changes the database and adds indexes, which may take a moment on a large catalog.
- Saving a large import takes a little longer than before, in exchange for the faster search.
- A column whose name or type is longer than 600 bytes is no longer offered as a duplicate.`,
    pl: `- **Certyfikat, który przedstawia serwer.** Test połączenia pokazuje teraz certyfikaty wysłane przez serwer: dla kogo i przez kogo zostały wydane oraz do kiedy są ważne. Gdy test nie powiódł się z powodu certyfikatu, „Zaufaj temu certyfikatowi” otwiera formularz połączenia z już wpisanym certyfikatem; nic się nie zmienia, dopóki go nie zapiszesz.
- **Ostrzeżenie, zanim certyfikat wygaśnie.** Lista baz danych oznacza administratorom zaufany certyfikat, który wygasa w ciągu 30 dni, a osoba, która zaplanowała importy tej bazy, dostaje o tym jedną wiadomość.
- **Szybsze wyszukiwanie.** Wyszukiwanie po nazwie i strona Duplikaty działają w dużym katalogu wielokrotnie szybciej.
- **Panel telemetrii dla administratorów.** Pamięć, żądania, importy i rozmiar katalogu w czasie, z menu użytkownika.
- **Jeden uszkodzony wiersz niczego nie psuje.** Wiersz zmieniony ręcznie we własnej bazie Hypatii tak, że nie da się go odczytać, nie psuje już listy, wyszukiwania, grafu ani zapytania. Jest po prostu pomijany.
- **Bezpieczniejsze importy z PostgreSQL.** Serwer nie może zalać Hypatii komunikatami ani zbyt dużymi wiadomościami; taki import kończy się błędem.
- **Wylogowanie przy logowaniu jednokrotnym** zawsze wylogowuje teraz także u dostawcy tożsamości, nawet gdy strona jeszcze się ładuje.
- **Kubernetes:** reguły sieciowe pozwalają łączyć się z bazą PostgreSQL Hypatii tylko samej Hypatii, a z Hypatią tylko ingressowi.

**Przed aktualizacją**
- Najpierw zrób kopię zapasową bazy danych. Aktualizacja zmienia bazę danych i dodaje indeksy, co w dużym katalogu może chwilę potrwać.
- Zapis dużego importu trwa nieco dłużej niż wcześniej, w zamian za szybsze wyszukiwanie.
- Kolumna, której nazwa lub typ ma więcej niż 600 bajtów, nie jest już proponowana jako duplikat.`,
  },
  {
    version: "0.7.0",
    date: "2026-12-18",
    en: `- **Redis over a connection.** Add a Redis like any other database and import it again whenever you like. Each logical database becomes a schema, each family of keys a key pattern such as \`session:{uuid}\`, with its type and whether its keys expire. The field names of hashes and JSON documents become columns.
- **Patterns, never key names.** Hypatia keeps only patterns: a part of a key name stays as written only when at least 20 keys share it, and everything else becomes a placeholder such as \`{id}\`, \`{email}\` or \`{x}\`. No value of any key is read.
- **Light on your Redis.** One import reads at most 100,000 keys or for 60 seconds, and an administrator can change both for each connection. An import that stopped early is marked "Sampled" and keeps what it did not reach.
- **A password only to a checked server.** Redis is given the password as it is, so Hypatia sends it only to a server whose certificate was checked, unless an administrator allows it for that connection.

**Before you update**
- Take a backup of the database first. The update changes the database.
- Redis Cluster and Sentinel, and a Redis without a password, cannot be connected yet.`,
    pl: `- **Redis przez połączenie.** Dodaj Redisa jak każdą inną bazę danych i importuj go ponownie, kiedy chcesz. Każda logiczna baza danych staje się schematem, a każda rodzina kluczy wzorcem kluczy, na przykład \`session:{uuid}\`, z typem i informacją, czy klucze wygasają. Nazwy pól haszy i dokumentów JSON stają się kolumnami.
- **Wzorce, nigdy nazwy kluczy.** Hypatia zachowuje tylko wzorce: część nazwy klucza zostaje w tej postaci tylko wtedy, gdy ma ją co najmniej 20 kluczy, a wszystko inne zastępuje symbol, na przykład \`{id}\`, \`{email}\` albo \`{x}\`. Żadna wartość żadnego klucza nie jest odczytywana.
- **Oszczędnie dla Redisa.** Jeden import czyta najwyżej 100 000 kluczy albo przez 60 sekund, a administrator może zmienić oba limity dla każdego połączenia. Import przerwany wcześniej jest oznaczony jako „Częściowy” i zachowuje to, do czego nie dotarł.
- **Hasło tylko do sprawdzonego serwera.** Redis dostaje hasło w postaci jawnej, więc Hypatia wysyła je tylko do serwera, którego certyfikat został sprawdzony, chyba że administrator zezwoli na to dla danego połączenia.

**Przed aktualizacją**
- Najpierw zrób kopię zapasową bazy danych. Aktualizacja zmienia bazę danych.
- Redis Cluster i Sentinel oraz Redis bez hasła nie mogą być jeszcze podłączone.`,
  },
  {
    version: "0.6.0",
    date: "2026-12-17",
    en: `- **Links to Toadie.** Say that a database, a schema or a table is the same as an entity of Toadie, or is used by one. Paste the address of the entity's page and Hypatia fills in the rest. The links open Toadie in a new tab, and what is below shows the links of what is above it.
- **A page for each entity of Toadie.** Toadie can link every resource, dataset and service to its page in Hypatia. The page lists the databases, schemas and tables linked to the entity, with their classifications and owners, and lets you link more.
- **Your own keys on a local start.** A local stack now makes its own encryption key and signing secret on its first start and keeps them in a volume of their own. No key is in the code any more. You sign in again once. A backup of a local stack now needs its keys too: the README says how to copy them.

**Before you update**
- Take a backup of the database first.
- To show the links, an administrator sets \`TOADIE_BROWSER_URL\` to the address of Toadie.
- If a local stack stored connection passwords with the key that used to be built in, start it once with that key as \`DATA_ENCRYPTION_KEY_PREVIOUS\`, as the README section "Keys" shows. Otherwise those passwords have to be entered again. A deployment with its own keys is not affected.`,
    pl: `- **Linki do Toadie.** Zaznacz, że baza danych, schemat lub tabela jest tym samym co encja Toadie albo że encja jej używa. Wklej adres strony encji, a Hypatia uzupełni resztę. Linki otwierają Toadie w nowej karcie, a to, co jest niżej, pokazuje linki tego, co jest wyżej.
- **Strona każdej encji Toadie.** Toadie może podlinkować każdy zasób, zbiór danych i usługę do jego strony w Hypatii. Strona wymienia bazy danych, schematy i tabele powiązane z encją, z ich klasyfikacjami i właścicielami, i pozwala dodać kolejne.
- **Własne klucze przy lokalnym uruchomieniu.** Lokalna instalacja przy pierwszym starcie tworzy teraz własny klucz szyfrowania i sekret do podpisywania i trzyma je we własnym wolumenie. W kodzie nie ma już żadnego klucza. Raz zalogujesz się ponownie. Kopia zapasowa lokalnej instalacji potrzebuje teraz także jej kluczy: README mówi, jak je skopiować.

**Przed aktualizacją**
- Najpierw zrób kopię zapasową bazy danych.
- Aby linki były widoczne, administrator ustawia \`TOADIE_BROWSER_URL\` na adres Toadie.
- Jeśli lokalna instalacja zapisała hasła połączeń kluczem, który był dawniej wbudowany, uruchom ją raz z tym kluczem jako \`DATA_ENCRYPTION_KEY_PREVIOUS\`, tak jak pokazuje sekcja „Keys” w README. W przeciwnym razie te hasła trzeba wpisać ponownie. Nie dotyczy to wdrożenia z własnymi kluczami.`,
  },
  {
    version: "0.5.0",
    date: "2026-12-17",
    en: `- **Owners.** A database, a schema or a table can have an owner: the team that answers for it. What is below inherits the owner, and the nearest one wins. An owner does not limit who may edit.
- **A list of owners.** Administrators keep the teams, each with a contact and a description. Everybody sees the contact next to what the team owns.
- **Find by owner.** The lists and the graph filter by owner or show what has none, and the home page counts the tables with an owner. Queries know \`owner\` and \`ownOwner\`.
- **Many tables at once.** Choose tables in the list and set or clear their owner together.
- **Agents read owners.** An agent can list the teams, find what a team answers for and see who answers for a table. It cannot change an owner.
- **A refreshed logo.**`,
    pl: `- **Właściciele.** Baza, schemat lub tabela może mieć właściciela: zespół, który za nią odpowiada. To, co jest poniżej, dziedziczy właściciela, a wygrywa najbliższy. Właściciel nie ogranicza tego, kto może edytować.
- **Lista właścicieli.** Administratorzy prowadzą listę zespołów, każdy z kontaktem i opisem. Kontakt widzą wszyscy przy tym, co należy do zespołu.
- **Szukanie po właścicielu.** Listy i graf filtrują po właścicielu albo pokazują to, co go nie ma, a strona główna liczy tabele z właścicielem. Zapytania znają \`owner\` i \`ownOwner\`.
- **Wiele tabel naraz.** Zaznacz tabele na liście i razem ustaw lub usuń ich właściciela.
- **Agenci czytają właścicieli.** Agent może wypisać zespoły, znaleźć to, za co zespół odpowiada, i zobaczyć, kto odpowiada za tabelę. Nie może zmienić właściciela.
- **Odświeżone logo.**`,
  },
  {
    version: "0.4.0",
    date: "2026-12-17",
    en: `- **Enter the passwords of your connections again.** Passwords stored by an older version can no longer be read, and imports over those connections wait until an administrator enters them again. Administrators see on the page of each database whether its password is needed. Nothing else is lost.
- **A password stays with its connection.** A stored password now works only with the exact settings it was entered for. If somebody changes the server of a connection outside Hypatia, the password is not sent there.
- **Trusted certificates.** An administrator can say which certificates a connection trusts, for a server with its own certificate or its own authority. The page of the database lists them and warns before they expire.
- **Clearer reasons.** When a certificate is the reason a connection fails, Hypatia says what is wrong: nobody vouches for it, it is for another name, or it has expired.
- **Better on a phone and with the keyboard.** Labels wrap and are no longer cut off, wide tables can be scrolled with the keyboard, hints open without a mouse, and the menu button has a name for screen readers.
- **Easier to read.** Labels and the titles of notices have enough contrast in every colour, in the light and the dark theme.
- **Faster.** The graph around a table or a column and the Duplicates page open sooner in large catalogs.
- **Small repairs.** One damaged import schedule no longer stops the others, the import history shows how many rows a page has, and the message that you have been signed out no longer gets lost.`,
    pl: `- **Wpisz ponownie hasła swoich połączeń.** Haseł zapisanych przez starszą wersję nie da się już odczytać, a importy przez te połączenia czekają, aż administrator wpisze je ponownie. Administratorzy widzą na stronie każdej bazy, czy trzeba wpisać hasło. Nic innego nie ginie.
- **Hasło zostaje przy swoim połączeniu.** Zapisane hasło działa teraz tylko z dokładnie tymi ustawieniami, z którymi je wpisano. Jeśli ktoś zmieni serwer połączenia poza Hypatią, hasło tam nie trafi.
- **Zaufane certyfikaty.** Administrator może wskazać, którym certyfikatom ufa połączenie, gdy serwer ma własny certyfikat albo własny urząd certyfikacji. Strona bazy wymienia je i ostrzega, zanim wygasną.
- **Jaśniejsze powody.** Gdy połączenie nie udaje się przez certyfikat, Hypatia mówi, co jest nie tak: nikt za niego nie poręcza, jest wystawiony na inną nazwę albo wygasł.
- **Wygodniej na telefonie i z klawiatury.** Etykiety zawijają się i nie są już ucinane, szerokie tabele można przewijać klawiaturą, podpowiedzi otwierają się bez myszy, a przycisk menu ma nazwę dla czytników ekranu.
- **Czytelniej.** Etykiety i tytuły komunikatów mają wystarczający kontrast w każdym kolorze, w jasnym i ciemnym motywie.
- **Szybciej.** Graf wokół tabeli lub kolumny oraz strona Duplikaty otwierają się szybciej w dużych katalogach.
- **Drobne poprawki.** Jeden uszkodzony harmonogram importu nie zatrzymuje już pozostałych, historia importów pokazuje, ile wierszy ma strona, a komunikat o wylogowaniu już nie ginie.`,
  },
  {
    version: "0.3.0",
    date: "2026-12-17",
    en: `- **Agents suggest, people approve.** What an agent enters about your tables and columns now waits on the new Suggestions page until somebody approves it. Decide on one or on a whole table at once, change the words first, or reject with a reason the agent can read. What waits is also shown on the page of each table and column.
- **Two kinds of write keys.** A key with "Write, with approval" only suggests, and so do the write keys you already have. Create a key with "Write, without approval" for an agent you trust to change the catalog at once.
- **A time for scheduled imports.** Choose the date and time of the next import. Later imports keep that time by your clock, also when the clocks change. Schedules you already have go on in UTC until you let them follow your time zone.
- **Passwords only for servers that were checked.** Hypatia no longer sends a database password to a server whose certificate it did not check, unless an administrator allows it for that connection. Imports from ClickHouse without a checked certificate, and from many MySQL 8 servers, stop until you choose a checked certificate or allow it.
- **Certificates of MySQL and MariaDB.** A connection to an IP address with a checked certificate now needs that address in the certificate's alternative names.
- **Small repairs.** A failed import says what went wrong and no longer shows a table of zeros. The tables on the graph no longer blink or stay hidden.`,
    pl: `- **Agenci proponują, ludzie zatwierdzają.** To, co agent wpisuje o tabelach i kolumnach, czeka teraz na nowej stronie Propozycje, aż ktoś to zatwierdzi. Można zdecydować o jednej propozycji albo o całej tabeli naraz, najpierw poprawić treść albo odrzucić propozycję z powodem, który agent przeczyta. Czekające propozycje widać też na stronie każdej tabeli i kolumny.
- **Dwa rodzaje kluczy do zapisu.** Klucz „Zapis z zatwierdzeniem” tylko proponuje zmiany, podobnie jak dotychczasowe klucze do zapisu. Dla zaufanego agenta, który ma od razu zmieniać katalog, utwórz klucz „Zapis bez zatwierdzenia”.
- **Pora zaplanowanych importów.** Wybierz datę i godzinę następnego importu. Kolejne importy trzymają się tej godziny według Twojego zegara, także po zmianie czasu. Dotychczasowe harmonogramy działają w UTC, dopóki nie wybierzesz dla nich swojej strefy czasowej.
- **Hasła tylko dla sprawdzonych serwerów.** Hypatia nie wysyła już hasła do bazy na serwer, którego certyfikatu nie sprawdziła, chyba że administrator zezwoli na to dla danego połączenia. Importy z ClickHouse bez sprawdzonego certyfikatu oraz z wielu serwerów MySQL 8 zatrzymają się, dopóki nie wybierzesz sprawdzania certyfikatu albo nie wydasz takiej zgody.
- **Certyfikaty MySQL i MariaDB.** Połączenie z adresem IP ze sprawdzaniem certyfikatu wymaga teraz tego adresu wśród alternatywnych nazw w certyfikacie.
- **Drobne poprawki.** Nieudany import mówi, co poszło nie tak, i nie pokazuje już tabeli z zerami. Tabele na grafie nie migają i nie pozostają ukryte.`,
  },
  {
    version: "0.2.0",
    date: "2026-12-16",
    en: `- **Unsaved text is safe.** Leaving a page with a description you have not saved now asks first, also when you click a link or go back.
- **Build a query in a form.** On the Query page, say what you are looking for and what it is connected to; Hypatia writes the query, which you can then change.
- **Scheduled imports.** An administrator can have a database imported every hour, every day or every week, and get an email when something changed or an import failed.
- **MySQL and MariaDB.** Hypatia now imports them over a connection, with their keys, checks and views. An account that cannot read a single row is enough.
- **Allowed values.** A column of an enumeration type shows what it can hold. Imports bring the values in and report the ones that came and went. In a query they are \`allowedValues\`.
- **Where a view's columns come from.** Importing a PostgreSQL, MySQL or MariaDB view now links each of its columns to the columns it is made of, and says whether they are copied, changed or summed up.`,
    pl: `- **Niezapisany tekst nie zginie.** Wyjście ze strony z niezapisanym opisem wymaga teraz potwierdzenia, także po kliknięciu linku lub powrocie do poprzedniej strony.
- **Zapytanie z formularza.** Na stronie Zapytania wystarczy wskazać, czego szukasz i z czym ma to być powiązane. Hypatia napisze zapytanie, które można dalej zmieniać.
- **Zaplanowane importy.** Administrator może ustawić import bazy co godzinę, codziennie lub co tydzień i dostać e-mail, gdy coś się zmieniło albo import się nie powiódł.
- **MySQL i MariaDB.** Hypatia importuje je teraz przez połączenie, razem z kluczami, ograniczeniami i widokami. Wystarczy konto, które nie może odczytać ani jednego wiersza.
- **Dozwolone wartości.** Kolumna typu wyliczeniowego pokazuje, co może zawierać. Import wczytuje te wartości oraz zgłasza dodane i usunięte. W zapytaniu to \`allowedValues\`.
- **Skąd pochodzą kolumny widoku.** Import widoku z PostgreSQL, MySQL lub MariaDB łączy teraz każdą jego kolumnę z kolumnami, z których powstaje, i pokazuje, czy dane są kopiowane, przekształcane czy agregowane.`,
  },
  {
    version: "0.1.0",
    date: "2026-12-15",
    en: `**The first version of Hypatia**, a catalog of your database schemas and of what they mean.

- **Import** the structure of PostgreSQL and ClickHouse databases over a connection, or of any other, such as Redis, from a document. Import again after a change: what you added stays, also when a table or column was renamed.
- **Describe** databases, schemas, tables and columns: what the data means, how it is classified (confidential, GDPR, PCI DSS or your own), where it comes from, what it is derived from and which columns hold the same data.
- **Find your way** with the explorer, filters, a graph of schemas, tables and columns, and a query language for questions such as "which columns named like an identifier are shorter than 8 bytes".
- **Connect an agent** over MCP, so it can fill in metadata from your documentation and code. Its changes are marked as such.

Hypatia never shows or stores the data in your tables.`,
    pl: `**Pierwsza wersja Hypatii**: katalogu schematów baz danych i tego, co one znaczą.

- **Importuj** strukturę baz PostgreSQL i ClickHouse przez połączenie, a każdej innej, na przykład Redis, z dokumentu. Po zmianach zaimportuj ponownie: to, co zostało dodane w Hypatii, zostaje, także gdy tabela lub kolumna zmieniła nazwę.
- **Opisuj** bazy, schematy, tabele i kolumny: co znaczą dane, jak są sklasyfikowane (poufne, RODO, PCI DSS lub własne klasyfikacje), skąd pochodzą, z czego powstają i które kolumny zawierają te same dane.
- **Znajduj** to, czego szukasz: w eksploratorze, przez filtry, na grafie schematów, tabel i kolumn oraz w języku zapytań, który odpowiada na pytania typu „które kolumny z identyfikatorami są krótsze niż 8 bajtów”.
- **Podłącz agenta** przez MCP, aby uzupełniał metadane na podstawie dokumentacji i kodu. Jego zmiany są odpowiednio oznaczone.

Hypatia nigdy nie pokazuje ani nie przechowuje danych z Twoich tabel.`,
  },
]
