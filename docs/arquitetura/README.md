# Investment Manager · Documentação funcional e técnica

**Versão de referência** IM-068 · **Atualização** 26 de dezembro de 2026

O Investment Manager organiza carteiras, operações e proventos e permite acompanhar a evolução dos investimentos. O investidor pode conferir quanto aplicou, quais preços sustentam a avaliação e como a carteira se comportou em relação ao CDI e ao Ibovespa. A execução de ordens permanece na corretora.

## Como consultar a documentação

- [Guia funcional e técnico em PDF](Investment_Manager_Guia.pdf) — investidores e equipes de produto podem começar pelas páginas 1 e 2. As páginas 3 a 5 apresentam a arquitetura, a API e as fontes de dados. As páginas 6 a 10 detalham os fluxos e o modelo de domínio. A página 11 resume a homologação e as limitações.
- [Diagramas editáveis em Draw.io](Investment_Manager_Diagramas.drawio) — material para desenvolvimento, revisão de arquitetura e planejamento de testes. As cinco abas correspondem às figuras do guia.

Para investigar uma diferença de rentabilidade, comece pelo caso de uso **UC05** na página 7. Os diagramas de atividades e sequência mostram como a aplicação verifica o histórico e o que acontece quando um índice está indisponível.

## Módulos funcionais

| Módulo | O que permite fazer |
| --- | --- |
| Acesso e carteiras | Autenticar o usuário, organizar carteiras e restringir o acesso aos respectivos dados. |
| Ativos, corretoras e operações | Consultar instrumentos, registrar compras e vendas e acompanhar quantidades, custos, preços médios e resultados realizados. |
| Importação da B3 | Conferir a prévia das planilhas de negociações e proventos, conciliar registros e confirmar a gravação dos lotes. |
| Proventos | Distinguir previsões de recebimentos e exportar os históricos de proventos e transações em CSV. |
| Posições e patrimônio | Consultar o custo antes da resposta dos provedores, identificar preços defasados e comparar a avaliação principal com a indicativa quando houver referências elegíveis. |
| Histórico e rentabilidade | Acompanhar a evolução patrimonial, selecionar períodos e comparar a rentabilidade ponderada com os índices disponíveis. |

## Arquitetura e tecnologias

A interface web usa **React, TypeScript, Vite e Axios**. O navegador envia requisições REST à API Java e apresenta as posições, a avaliação de mercado e os gráficos à medida que as respostas chegam.

O backend usa **Java 21 e Spring Boot 4.1.1**. O Spring Security valida a autenticação por JWT. Os serviços verificam o acesso à carteira, processam as operações e calculam as posições com precisão decimal. O Spring Data JPA, o Hibernate e o JDBC fazem a persistência no **PostgreSQL 17**. O Flyway versiona as alterações de esquema. O ambiente local utiliza Docker Compose para o PostgreSQL e o **Redis 7**.

### Como interpretar os valores do painel

1. **Custo e quantidade** derivam das operações. Continuam disponíveis quando falta uma cotação.
2. **Patrimônio com preços datados** é a referência principal. Entre preços do mesmo pregão, o fechamento oficial tem prioridade. A interface sinaliza defasagens e cobertura parcial.
3. **Patrimônio indicativo** pode usar referências sem data de fechamento para ativos defasados ou sem preço datado. A estimativa só aparece como total quando há cobertura suficiente. Esses preços ficam fora das séries históricas, da rentabilidade e dos resultados realizados.
4. **Rentabilidade comparada** usa uma base comum de 0% no primeiro ponto válido da carteira. Os indicadores mantêm o retorno original. Quando a carteira tem cobertura, o gráfico pode exibi-la com os dois índices, com apenas um ou sozinha.

## Integrações e homologação

A configuração homologada na IM-068 utilizou **COTAHIST atualizado e Capital Agora habilitado**. A tabela distingue essa configuração das demais integrações implementadas.

| Fonte | Uso e limites na IM-068 |
| --- | --- |
| B3 · COTAHIST | Os arquivos ZIP anuais locais fornecem fechamentos por pregão. A substituição do arquivo é manual. A API prepara os dados na inicialização ou sob demanda e mantém versões no PostgreSQL. |
| Capital Agora | Fornece cotações datadas de ações e fundos imobiliários em lote. Um pregão mais recente pode atualizar a avaliação. |
| Brapi autenticada | Consulta instrumentos e preços, complementa históricos e fornece a série do IBOV, conforme a cobertura e a franquia disponíveis. |
| Banco Central · SGS | A série 12 fornece as taxas diárias do CDI. A comparação aplica a taxa do dia útil anterior e usa o calendário de publicação do CDI. |
| CoinGecko | Fornece preços em reais para BTC e ETH. Outras criptomoedas podem permanecer sem avaliação. |
| Tesouro Transparente | Fornece preços e taxas em CSV para os títulos compatíveis do Tesouro Direto. |
| Brapi pública | **Implementada e desabilitada por padrão.** A lista pública pode fornecer referências indicativas. Homologação real pendente. |
| HG Brasil | **Implementada e desabilitada por padrão.** Fornece IBOV, IFIX, dólar e euro para a faixa de mercado. Homologação real pendente. |

### Cache, cobertura e resiliência

A API verifica a cobertura local antes de consultar os provedores de histórico. O Redis reaproveita respostas por prazo limitado, e a memória do processo mantém dados como as cotações anuais por ativo. Na indisponibilidade do cache, uma série completa de CDI ou IBOV no PostgreSQL continua utilizável.

A aplicação distingue pregões da B3 de dias de publicação do CDI. Uma lacuna de preço pode limitar o período confirmado de uma posição aberta. Os dois índices são verificados separadamente. A sincronização de lacunas usa lotes limitados, e o sistema registra quando reavaliar ausências persistentes.

A migração **V26** registra pausas de fornecedores e tentativas diárias da HG Brasil. O esgotamento mensal confirmado da Brapi suspende novas tentativas autenticadas até a reavaliação da franquia. A **V27** registra verificações de cobertura dos índices. O desempenho da primeira consulta após expiração do cache continua sendo um ponto de monitoramento.

## Arquitetura e diagramas UML

| Aba do Draw.io | Página do guia | O que o diagrama mostra |
| --- | --- | --- |
| 01 Arquitetura | 3 | Comunicação entre navegador, API, provedores, arquivos locais, PostgreSQL e Redis. |
| 02 Casos de uso | 6 | Ações do investidor e etapas obrigatórias ou condicionais, incluindo a comparação de rentabilidade. |
| 03 Classes | 8 | Relações entre usuário, carteira, corretora, ativo, transação e provento, além do serviço que calcula a posição. |
| 04 Atividades | 9 | Decisões do UC05 sobre acesso, período, cobertura e disponibilidade de cada índice. |
| 05 Sequência | 10 | Ordem das mensagens entre o painel, a API, os serviços locais e os provedores durante o UC05. |

### Visualizar e editar

1. Para leitura, abra o PDF pelo link no início deste índice.
2. Para editar, baixe o arquivo `.drawio` pelo botão **Download raw file** do GitHub.
3. Abra o arquivo no aplicativo draw.io Desktop ou em [diagrams.net](https://app.diagrams.net/), escolhendo o arquivo no dispositivo.
4. Selecione a aba desejada. Trabalhe em uma cópia e salve no formato `.drawio` para preservar as cinco abas e os elementos editáveis.

## Escopo e evolução

A referência desta documentação é a homologação da [API na IM-068](https://github.com/alexandredionizio/investment-manager/commit/642a343105a0d6873ecfc678857d12264d2774b2) e da [interface na IM-068](https://github.com/alexandredionizio/investment-manager-web/commit/6ec98bb3463ba04832ff287880a353d8dec77af0). A publicação do código no GitHub é independente da implantação em produção.

O guia registra a automação parcial de cadastros na importação como trabalho em andamento. A revisão da classificação de proventos, a administração do COTAHIST pela interface e a homologação real das duas fontes opcionais são propostas de evolução para além da IM-068.

[Voltar ao README do projeto](../../README.md)
