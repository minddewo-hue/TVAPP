'use strict';

const fs = require('node:fs');
const path = require('node:path');

const envFile = path.join(__dirname, '..', 'server', '.env');
const env = {};
for (const line of fs.readFileSync(envFile, 'utf8').split(/\r?\n/)) {
  if (!line || line.startsWith('#')) continue;
  const index = line.indexOf('=');
  if (index > 0) env[line.slice(0, index).trim()] = line.slice(index + 1).trim();
}

async function main() {
  const started = Date.now();
  const response = await fetch(`${env.LLM_BASE_URL}/chat/completions`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${env.LLM_API_KEY}`
    },
    body: JSON.stringify({
      model: env.LLM_MODEL,
      messages: [
        {
          role: 'system',
          content: '你是儿童内容安全审核员，只输出一个 JSON 对象，不要 Markdown，不要解释。'
        },
        {
          role: 'user',
          content: '判断标题“三年级英语动物动画，磨耳朵”是否适合 8 岁孩子。'
            + '输出 {"decision":"allow|reject|review","reason":"简短理由"}'
        }
      ],
      max_tokens: 1600,
      temperature: 0.1,
      thinking: { type: 'disabled' }
    })
  });
  const json = await response.json();
  const message = json.choices && json.choices[0] && json.choices[0].message;
  console.log('status:', response.status, 'latency:', Date.now() - started,
    'finish:', json.choices && json.choices[0] && json.choices[0].finish_reason);
  console.log('content:', JSON.stringify(message && message.content));
  console.log('reasoning:', JSON.stringify((message && message.reasoning_content || '').slice(0, 300)));
  console.log('usage:', JSON.stringify(json.usage));
}

main().catch(error => {
  console.error('error:', error.message);
  process.exitCode = 1;
});
