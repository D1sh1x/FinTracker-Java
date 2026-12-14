async function openDemo() {
  const key = window.location.hash.slice(1);
  if (!/^[a-f0-9]{48,128}$/.test(key)) return;

  const status = document.getElementById("status");
  status.textContent = "Открываю учебный стенд…";
  try {
    const response = await fetch("/demo/session", {
      method: "POST",
      headers: { "Content-Type": "text/plain" },
      body: key,
    });
    if (!response.ok) {
      status.textContent = "Ссылка не принята. Проверьте, что открыли её целиком.";
      return;
    }
    window.location.replace("/#overview");
  } catch {
    status.textContent = "Стенд не отвечает. Обновите страницу через несколько секунд.";
  }
}

void openDemo();
