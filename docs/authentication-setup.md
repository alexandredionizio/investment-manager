# Cadastro, recuperação e Google

## Estado e compatibilidade

O login por senha continua usando BCrypt e o JWT da aplicação. A migração **V25** mantém os usuários existentes ativos, com os mesmos IDs e vínculos financeiros. Novos cadastros ficam inativos até confirmar o e-mail. O índice de e-mail usa `lower(trim(email))`; se houver contas legadas que colidam por caixa/espaços, a migração interrompe com segurança, sem mesclar ou excluir contas. A migração não foi aplicada ao banco real pelo agente.

O endpoint antigo `POST /api/v1/users` agora passa pelo mesmo cadastro com ativação e responde `202` com mensagem genérica; não retorna a identidade de uma conta nem permite pular a confirmação. O frontend usa `/api/v1/auth/register`. Não há vinculação automática de conta Google por e-mail. Se o endereço já estiver cadastrado por senha, use o método original e a recuperação por e-mail. Uma conta Google é reconhecida pelo `sub`, mesmo se seu e-mail mudar; conta somente Google não recebe recuperação de senha local.

## Variáveis de ambiente

Configure no processo do **backend**, sem adicionar valores secretos ao Git:

| Variável | Finalidade / padrão local |
| --- | --- |
| `AUTH_FRONTEND_URL` | Origem do frontend, sem caminho: `http://localhost:5173` |
| `AUTH_MAIL_FROM` | Remetente autorizado no SMTP |
| `SMTP_HOST` | Host do SMTP; necessário para cadastro e envio de links |
| `SMTP_PORT` | `587` |
| `SMTP_USERNAME`, `SMTP_PASSWORD` | Usuário e senha de aplicação do provedor |
| `SMTP_AUTH` | `true`; `false` somente para servidor local sem autenticação |
| `SMTP_STARTTLS` | `true`, obrigatório quando habilitado |
| `GOOGLE_LOGIN_ENABLED` | `false`; habilite após configurar o cliente |
| `GOOGLE_CLIENT_ID`, `GOOGLE_CLIENT_SECRET` | Cliente OAuth Web; segredo somente no backend |
| `GOOGLE_REDIRECT_URI` | `http://localhost:8080/login/oauth2/code/google` |
| `AUTH_COOKIE_SECURE` | `false` no HTTP local; `true` em produção HTTPS |
| `JWT_SECRET`, `JWT_EXPIRATION` | Configuração JWT existente; preserve o segredo atual |

No **frontend**, mantenha `VITE_API_URL=http://localhost:8080/api/v1` (ajuste para seu ambiente). Nenhum segredo Google/SMTP vai no Vite. Reinicie o backend e o Vite após mudar variáveis.

## SMTP

Use um SMTP que você já possua ou um plano gratuito, com remetente autorizado. Para Gmail, quando disponível na conta, utilize senha de aplicativo e verificação em duas etapas, host `smtp.gmail.com`, porta `587`, autenticação e STARTTLS habilitados. Não use a senha normal da conta no código. Consulte os limites e requisitos do seu provedor.

Para validação inteiramente local, um servidor capturador de e-mails como Mailpit pode ser executado separadamente: SMTP local na porta `1025`, `SMTP_AUTH=false`, `SMTP_STARTTLS=false`, remetente de teste. Isso comprova o fluxo local, **não** a entrega real em caixas de entrada. Nenhum servidor de e-mail foi criado ou credencial configurada automaticamente.

O serviço verifica a conexão antes de aceitar solicitações de links e informa indisponibilidade. O envio SMTP ocorre fora de transações. Se falhar após criar a conta, a conta permanece inativa: após restabelecer o SMTP, use **Reenviar confirmação**. Se o aviso após redefinição falhar, a tela informa que a senha foi alterada e que o aviso não pôde ser enviado; não há fila de reenvio desse aviso.

## Google OAuth / OpenID Connect

1. No Google Cloud Console, selecione/crie o projeto e configure a tela de consentimento em Google Auth Platform. Informe nome do aplicativo, contatos e público. Em modo de teste, inclua os usuários autorizados para teste.
2. Crie um cliente OAuth do tipo **Aplicativo da Web**. Configure como URI de redirecionamento autorizado exatamente `http://localhost:8080/login/oauth2/code/google` (ou a URL HTTPS do backend em produção). O retorno OAuth é no backend, não na rota React.
3. Copie Client ID e Client Secret para as variáveis **do backend** e habilite `GOOGLE_LOGIN_ENABLED=true`. Não envie os segredos pelo chat.
4. Inicie por **Continuar com Google**. O Spring executa Authorization Code com PKCE, state, nonce e validação OIDC de assinatura, emissor, público-alvo e validade. Os escopos são somente `openid email profile`.
5. Após validação, o navegador volta a `/auth/google`. Uma sessão HttpOnly temporária, válida por dois minutos e consumida uma única vez, entrega o JWT via POST com origem verificada. JWT, ID token e access token não são enviados na URL do frontend.

Use o mesmo hostname em frontend/backend locais (`localhost` em ambos, sem misturar `127.0.0.1`). Em produção, use HTTPS e frontend/backend no mesmo site (por exemplo `app.exemplo.com` e `api.exemplo.com`) para compatibilidade com SameSite=Lax. Se houver múltiplas instâncias, mantenha afinidade de sessão durante a ida e volta OAuth. Não habilite logs de requisições/corpos, SQL bind, SMTP debug ou DEBUG OAuth em produção: podem expor códigos, tokens ou credenciais. Configure o proxy para não registrar a query do callback OAuth. Configure IP real apenas via proxy confiável; os limites usam `getRemoteAddr`, não confiam diretamente em `X-Forwarded-For` enviado pelo cliente.

Referências oficiais: [Google OIDC](https://developers.google.com/identity/openid-connect/openid-connect), [Spring Security OAuth2 Login](https://docs.spring.io/spring-security/reference/servlet/oauth2/), [PKCE no Spring](https://docs.spring.io/spring-security/reference/api/java/org/springframework/security/oauth2/client/web/OAuth2AuthorizationRequestCustomizers.html).

## Validação funcional

1. Confirme que um usuário antigo ainda acessa suas carteiras. Cadastre outro endereço; tente entrar antes da ativação e confirme que é bloqueado.
2. Abra o e-mail, confirme explicitamente na tela e faça login. A conta nova não deve ver carteiras da antiga. Repetir o cadastro não deve trocar senha/nome nem criar outro usuário.
3. Solicite outro link de confirmação e verifique que o link anterior deixou de funcionar. Reutilize um link consumido: a tela deve indicar link inválido/expirado/utilizado.
4. Solicite recuperação para endereço cadastrado e inexistente: a resposta deve ser genérica. Redefina pelo link; confira o aviso por e-mail, recusa da senha antiga e recusa de requisições usando um JWT antigo. Links de recuperação valem 30 minutos; confirmação, 24 horas.
5. Sem SMTP disponível, confirme que a tela informa falha, sem anunciar envio. Verifique limite de solicitações repetidas e reabilitação após a janela: até 3 solicitações por endereço/hora; login até 10 por endereço/15 minutos; até 30 por IP/operação/15 minutos.
6. Com Google configurado, teste consentimento, cancelamento, novo usuário e novo login do mesmo usuário. Confira que contas com o mesmo e-mail cadastrado por senha não são vinculadas automaticamente. Saia e entre novamente; os dados devem continuar na mesma conta.
7. Confira os formulários no celular e no desktop, erros de campo, processamento e cliques repetidos.

Os testes automatizados utilizam PostgreSQL temporário, SMTP simulado e JWKS local de teste. A entrega de e-mail e o consentimento/login no Google real permanecem dependentes das credenciais e da validação funcional acima. A suíte geral não foi executada.
