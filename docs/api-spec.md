# moeum-api 명세

프론트 팀원이 작성한 「구매자 플로우 화면별 API」를 기준으로 하고,
서버 관점에서 누락·정정이 필요한 부분을 반영했다.

**표시 규칙**
- 🆕 서버가 추가 제안한 항목
- ⚠️ 원본에서 정정이 필요한 항목

---

## 0. 호출 구조

```
브라우저(Client Component) ──→ moeum-api    직접 · CORS + 세션 인증
apps/web Server Component  ──→ moeum-api    렌더 시 직접 · 서버 간 통신
```

BFF 계층은 두지 않는다. CORS·SameSite는 브라우저 발 호출(CSR)에만 적용된다.

**인증: 세션 쿠키 (httpOnly).**
카카오 access/refresh 토큰은 브라우저에 내려보내지 않고 서버가 보관한다.

---

## 1. 엔드포인트 목록

| # | 엔드포인트 | 용도 | 소비 화면 | 인증 |
|---|---|---|---|---|
| 1 | `GET /products/{id}` | 상품 정적 정보 | B1 · B1-O · B2 · B5 | 불필요 |
| 2 | `GET /products/{id}/availability` | 모집 현황 · 재고 (휘발성) | B1 · B2 | 불필요 |
| 3 | `GET /me` | 로그인 사용자 프로필 | B4 · B5 | 필요 |
| 4 | `GET·PUT /me/address` | 배송지 조회 · 등록 | B4 · B5 | 필요 |
| **4-2** 🆕 | `GET·PUT /me/refund-account` | 환불 계좌 조회 · 등록 (**필수**) | **B5** | 필요 |
| **4-3** 🆕 | `GET /me/phone` | 알림 받을 번호 조회 (D-064) | B4 · B5 | 필요 |
| **4-4** 🆕 | `POST /me/phone/verification` | 인증번호 문자 받기 | B4 · B5 | 필요 |
| **4-5** 🆕 | `POST /me/phone/verification/confirm` | 인증번호 확인 → 알림 받을 번호 저장 | B4 · B5 | 필요 |
| 5 | `POST /checkout-sessions` | 결제 세션 생성 + **재고 홀드** | **B2 옵션·수량 확정** | 필요 |
| 6 | `POST /checkout-sessions/{id}/release` | 홀드 해제 (멱등) | B5 이탈 | 필요 |
| 7 | `POST /checkout-sessions/{id}/pay` | 주문 확정 + PG 결제 준비 | B5 결제하기 | 필요 |
| **8** 🆕 | `POST /orders/{orderToken}/confirm` | **승인 확정** | 복귀 페이지 | 필요 + 소유권 |
| 9 | `GET /orders/{orderToken}` | 결제 결과 조회 (읽기 전용) | 복귀 페이지 | 필요 + 소유권 |
| **10** 🆕 | `GET /orders/{orderToken}/second-payment` | 2차금 상태 조회 (읽기 전용). 금액은 없다 — 8절 | B9 | 필요 + 소유권 |
| **11** 🆕 | `POST /orders/{orderToken}/second-payment` | 2차금 PG 준비 | B10 | 필요 + 소유권 |
| 12 | `GET /auth/kakao/login` | state 발급 + 카카오 인가 URL로 302 | B3 진입 | 불필요 |
| 13 | `GET /auth/kakao/callback` | state 검증 → 토큰 교환 → 세션 발급 | B3 콜백 | 불필요 |
| 14 | `POST /auth/logout` | 세션 폐기 | 어디서든 | 필요 |
| **15** 🆕 | `GET /seller/orders` | 셀러 주문 목록 + 탭 건수 | **G6** · G5-O(판매별) | 필요 (셀러) |
| **16** 🆕 | `GET /seller/orders/{orderNo}` | 주문 상세 드로어 | **G6** | 필요 (셀러) |
| **17** 🆕 | `GET /seller/orders/second-charge` | 2차금 청구 대상 · 금액 미리보기 | **S10** | 필요 (셀러) |
| **18** 🆕 | `POST /seller/orders/second-charge` | 2차금 일괄 청구(알림 재발송) | **S10** | 필요 (셀러) |
| **19** 🆕 | `GET /seller/home` | 셀러 홈 — 처리할 주문 · 진행 중 판매 · 최근 주문 | **G1** | 필요 (셀러) |
| **20** 🆕 | `GET /admin/sellers` | 심사 신청자 목록 (운영자). 프록시가 외부 호출을 막는다 | — | 프록시 |
| **21** 🆕 | `GET /me/orders/in-progress` | 진행 중인 결제 목록. 잃어버린 orderToken 을 되찾는다 | **B6** | 필요 (구매자) |
| **22** 🆕 | `GET /me/orders` | 나의 구매 목록. 탭(전체·공동구매·단독판매) · 상태 배지 · 취소 가능 여부 · 낸 금액(D-060) | **B13** | 필요 (구매자) |
| **23** 🆕 | `GET /stores` | 셀러 리스트. 승인된 셀러의 공개 프로필 + 이름 검색 (D-061) | **셀러 리스트** | 불필요 |

> 🆕 **#8이 없으면 결제가 완료되지 않는다.**
> point3는 웹훅을 주지 않는다. 가맹점 서버가 `POST /capture/v2/{sessionId}`를 **직접 호출**해야 출금이 일어난다.
> 원본의 "CONFIRMING(웹훅 미도달)" 표현은 정정이 필요하다. ⚠️

---

## 2. B1 / B1-O · 상품 페이지 (SSR)

### `GET /products/{id}` — 정적 정보 (Data Cache + revalidateTag)

| 필드 | 화면 표시 | 비고 |
|---|---|---|
| `id` | — | 라우트 파라미터 |
| `saleType` | 배지 2차 공구 / 단독 판매 | `GROUP` \| `SOLO`. B1 ↔ B1-O 분기 키 |
| `title` / `images[]` | 상품명 · 이미지 | |
| `seller.id` / `.name` | 헤더 셀러 이름 | B2·B5에서 재사용 |
| `seller.storeSlug` 🆕 | 셀러 페이지로 가는 링크 | `meoum.store/{storeSlug}`. 공개 주소다 (D-051) |
| `minOrderAmount` | 10,000원부터 주문 가능 | |
| `shippingStartText` | 8월 20일(월) 순차발송 | 서버가 문자열로 포맷 |
| `recruitDeadline` | D-5 | 서버가 렌더 시점에 계산 |
| `recruitTarget` | 68/100명의 분모 | `GROUP`만 |
| `description` | 상품상세설명 | Lexical JSON, ADR 0001 |
| `status` | 구매하기 활성/비활성 | `SELLING` \| `SOLD_OUT` \| `CLOSED` \| `PAUSED` |
| `options[]` | B1 헤드라인 가격 · B2 목록 | 항상 1개 이상 |

B1 헤드라인 가격은 `options[0].deposit1Amount`. 상품 자체의 `price` 필드는 없다.

### `GET /products/{id}/availability` — 휘발성 (no-store)

| 필드 | 화면 표시 | 비고 |
|---|---|---|
| `recruitedCount` | 모집 68/100명의 분자 | **확정 주문 기준 — hold 미포함** |
| `stock` | 재고 5개 | 폼 전체. `stockMax - held - sold` |
| `options[].stock` 🆕 | 스티퍼 상한 | **선택한 옵션의 값을 쓴다** (D-054). 옵션 재고가 있으면 폼 재고와 옵션 재고 중 작은 쪽, 없으면 폼 재고와 같다 |
| `status` | 구매하기 활성/비활성 | 품절·마감 실시간 반영 |
| `fetchedAt` | — | `initialDataUpdatedAt`으로 전달 |

---

## 3. B2 · 옵션 선택 바텀시트

옵션 **목록**을 위한 별도 조회 API는 없다 — #1 응답의 `options[]` 를 재사용한다.
가격은 옵션마다 **절대값**이다 (기준가 + 추가금 방식이 아님).

⚠️ 다만 **옵션·수량을 확정하는 순간 `POST /checkout-sessions` 를 호출한다** (6번 참고).
이 시점에 재고가 홀드되고 30분 타이머가 시작된다. 실패하면 B4 로 넘어가지 않는다.

| 필드 | 화면 표시 | 비고 |
|---|---|---|
| `maxPerUser` | 1인당 최대 N개 구매 가능 (null 이면 표시하지 않는다) | 셀러가 폼마다 정하는 값, null 이면 무제한. 스티퍼 상한 = `min(stock, maxPerUser)`. 주문 1회 수량만 검사한다 — 이전 주문 · 살아 있는 홀드와 합산하지 않는다 |
| `options[].id` | — | 결제 세션 생성에 전달 |
| `options[].name` | 옵션 A | 옵션 1개뿐인 상품은 상품명과 같을 수 있음 |
| `options[].deposit1Amount` | 32,000원 | **1차금 절대값** — B5 청구 전액 |
| `options[].deposit2Amount` | — | 2차금 순수 상품 잔금. 1차금이 전액이면 0 |
| `options[].optionAmount` | — | `deposit1 + deposit2`. 배송비는 포함하지 않는다 |
| `seller.shippingFee` | — | ⚠️ **옵션이 아니라 폼 수준이다.** 주문 묶음당 1회. 폼에 정한 배송비가 있으면 그것, 없으면 셀러 기본값 (D-053) |
| `seller.freeShippingOver` | — | 이 금액 이상이면 배송비 면제. `null`이면 미적용 |

🆕 `options[].stock` — **옵션별 재고가 생겼다** (D-054). 다만 이 정적 응답에는 없고
`/availability` 의 `options[].stock` 으로 받는다 — 재고는 휘발성이라 캐시되는 응답에 섞지 않는다.
옵션 재고를 쓰지 않는 폼도 같은 필드를 준다(폼 재고와 같은 값). 화면은 늘 이 값을 스티퍼 상한으로 쓴다.

⚠️ `options[].shippingFee` — **옵션별 배송비는 없다.**
배송비는 **주문 묶음당 1회**다. 옵션마다 실어 보내면 옵션 수량만큼 배송비가 붙는 것으로
오해하기 쉽다. 옵션 총액에서도 배송비를 빼고 `optionAmount = deposit1 + deposit2` 로만 내려보낸다.

"1차/2차"는 구매자가 언제 결제하느냐를 가리키지, 셀러가 언제 입력하느냐가 아니다.

---

## 4. B3 · 소셜 간편가입 (CSR)

카카오 로그인은 인가 코드 흐름. **moeum-api가 로그인 시작·콜백·토큰 교환·세션 발급까지 전부 갖는다.**

| 단계 | 처리 |
|---|---|
| 1. `GET /auth/kakao/login` | state 발급(httpOnly 쿠키) + returnTo 저장 → 카카오 인가 URL로 302 |
| 2. 카카오 동의 화면 | 동의하면 code 발급. 취소하면 code 없이 `?error=access_denied` |
| 3. `GET /auth/kakao/callback` | 쿠키의 state 대조(CSRF) → code·토큰 교환 → 프로필 조회 → 계정 조회/생성 → 세션 Set-Cookie |
| 4. 복귀 | 저장해둔 returnTo(상대 경로 검증 후)로 302 |

### 토큰 보관 ⚠️

- **카카오 access/refresh 토큰은 서버에만 보관**한다 (Redis 또는 DB). 브라우저에 내려보내지 않는다
- 우리 서비스 인증과 카카오 인증은 별개다 — 카카오 토큰은 신원 확인용이고,
  이후 API 호출에는 **우리 세션 쿠키**를 쓴다
- 카카오 토큰을 계속 보관할 이유(알림톡 발송, 프로필 갱신)가 없다면 로그인 후 폐기해도 된다

### 응답

| 응답 | 비고 |
|---|---|
| `302 + Set-Cookie` | 세션 발급까지 moeum-api가 전부 처리 후 returnTo로 리다이렉트 |
| `4xx` | code 만료·재사용, redirectUri 불일치 등 |

세션 갱신은 프론트가 관여하지 않는다. `401`을 받으면 로그인(#12)으로 보낸다.

---

## 5. B4 · 배송지 입력 (CSR)

### `GET · PUT /me/address`

| 필드 | 화면 표시 | 비고 |
|---|---|---|
| `recipientName` | 받는 사람 · 이름 | ⚠️ 카카오 닉네임과 별개로 직접 입력 |
| `phone` | 휴대폰 번호 | 형식 검증은 서버가 |
| `postalCode` | 배송 주소 · 검색 | 우편번호 검색은 프론트가 외부 API 직접 호출 |
| `address1` / `address2` | 주소 · 상세주소 | |
| `memo` | 배송 메모 (선택) | 자유 입력 |

**단일 배송지.** 주소록(복수) 아님. 묶음 배송이라 주문당 하나면 충분하다.
1차금 결제 때 한 번 받고 2차금 청구 시 재수집하지 않는다.

---

## 5-2. B5 · 환불 계좌 등록 🆕 (D-057)

### `GET · PUT /me/refund-account`

| 필드 | 화면 표시 | 비고 |
|---|---|---|
| `bank` | 은행 | **필수.** 화면의 선택지 문자열을 그대로 보낸다 (최대 30자) |
| `accountNo` | 계좌번호 | **필수.** 하이픈은 있어도 없어도 된다 — 서버가 숫자만 남겨 저장한다 |
| `holderName` | 예금주 | **필수.** 받는 사람 이름과 다를 수 있어 따로 받는다 |

```json
// PUT 요청
{ "bank": "국민은행", "accountNo": "1002-123-456789", "holderName": "홍길동" }

// 200 · GET 응답 (등록 전이면 본문 없이 204)
{ "bank": "국민은행", "accountNoMasked": "****6789", "holderName": "홍길동",
  "updatedAt": "2026-09-15T21:00:00" }
```

> 🆕 **`/pay` 는 환불 계좌가 없으면 400 (`REFUND_ACCOUNT_REQUIRED`) 이다.**
> 배송지와 같은 자리의 선행 조건이고, **공동구매·단독(재고) 판매를 가리지 않는다.**
> 정산이 끝난 뒤의 환불(S14 · B8-C3)은 결제 수단으로 되돌릴 수 없어, 그때 돈을 보낼
> 곳이 이 계좌밖에 없다.

**단일 계좌.** 계좌부가 아니라 덮어쓰기다. 배송지와 같은 모양이지만 **주문 시점
스냅샷을 뜨지 않는다** — 환불은 몇 주 뒤에 일어나고 그때 살아 있는 계좌로 보내야 한다.

⚠️ **조회 응답에 전체 계좌번호는 나가지 않는다.** 뒤 네 자리(`accountNoMasked`)만
내려간다. 수정 화면에서는 전체 번호를 다시 입력받아야 한다 — 이전 값을 프리필할 수 없다.

---

## 5-3. 알림 받을 번호 · 문자 인증 🆕 (D-064)

주문 알림톡은 **여기서 인증한 번호로 간다.** 인증 전이면 예전처럼 배송지 번호(수령인)로 간다.
배송지 번호와 **다른 칸**이다 — 선물 주문이면 받는 사람과 구매자의 번호가 다르고, 알림은 구매자에게 가야 한다.
**결제의 선행 조건은 아니다** (인증하지 않아도 `/pay` 는 막히지 않는다).

### 흐름

```
[번호 입력] → POST /me/phone/verification        → 문자 발송, 3분 타이머 · 1분 재요청 타이머 시작
[6자리 입력] → POST /me/phone/verification/confirm → 200 이면 완료
```

### `POST /me/phone/verification`

```json
// 요청
{ "phone": "010-1234-5678" }

// 200
{ "expiresAt": "2026-09-17T12:03:00", "resendAvailableAt": "2026-09-17T12:01:00" }
```

| 오류 | 상태 | 화면 처리 |
|---|---|---|
| `PHONE_VERIFICATION_TOO_SOON` | 429 | 1분에 한 번. `resendAvailableAt` 까지 버튼을 막는다 |
| `PHONE_VERIFICATION_DAILY_LIMIT` | 429 | 하루 5번 — 구매자 기준 · 번호 기준 각각. 내일 다시 |
| `SMS_SEND_FAILED` | 502 | 못 보냈다. 번호를 확인하고 **바로 다시 요청할 수 있다** |
| `SMS_SEND_UNCERTAIN` | 503 | 늦게 도착할 수 있다. **입력칸은 그대로 열어 둔다** — 받은 번호로 인증된다. 안 오면 1분 뒤 재요청 |
| `INVALID_INPUT` | 400 | 휴대폰 번호 형식이 아니다. `010` 은 가운데 4자리, `011·016~019` 는 3~4자리 |

⚠️ **다시 받으면 앞의 인증번호는 쓸 수 없다.** 마지막 것만 유효하다.

### `POST /me/phone/verification/confirm`

```json
// 요청 — phone 은 인증번호를 요청한 그 번호 (하이픈 유무는 상관없다)
{ "phone": "010-1234-5678", "code": "123456" }

// 200
{ "phoneMasked": "010-****-5678", "verifiedAt": "2026-09-17T12:01:30" }
```

| 오류 | 상태 | 화면 처리 |
|---|---|---|
| `PHONE_VERIFICATION_MISMATCH` | 400 | 틀렸다. `message` 에 "(남은 기회 N번)" 이 실린다 |
| `PHONE_VERIFICATION_LOCKED` | 400 | 5번 틀렸다. 새 인증번호를 받아야 한다 |
| `PHONE_VERIFICATION_EXPIRED` | 400 | 3분이 지났다. 다시 요청 |
| `PHONE_VERIFICATION_NOT_FOUND` | 400 | 요청한 적이 없거나, **요청한 번호와 다른 번호**거나, 이미 쓴 인증번호다 |

### `GET /me/phone`

인증한 번호가 없으면 본문 없이 **204**. 있으면 위 confirm 응답과 같은 모양이다.
⚠️ 전체 번호는 내려가지 않는다(`phoneMasked`). 번호를 바꿀 때는 새 번호로 다시 인증한다.

---

## 6. B5 · 1차금 결제 (CSR)

> ⚠️ **청구액은 판매 유형에 따라 갈린다** (D-046).
> - **공동구매** — 배송비가 2차 결제로 이연되어 **B5 청구액은 옵션가뿐**이다.
>   와이어프레임의 "상품 32,000원 + 배송비 2,500원 = 총 34,500원"은 이 경우 갱신이 필요하다.
> - **단독 판매** — 2차금 단계가 없어서(domain.md 1절) 이연할 곳이 없다.
>   **배송비까지 1차금에서 받는다** — 와이어프레임 표기가 그대로 맞다.
>
> 화면에서 직접 더하지 말고 `POST /checkout-sessions` 응답의 **`firstPaymentAmount`** 를 쓴다.
> 이 값에 규칙이 반영돼 있고, 결제창에 뜨는 금액과 같다.

### `POST /checkout-sessions` — B2 옵션·수량 확정 시 호출, 재고 홀드 시작 ⚠️

⚠️ **호출 시점이 B5 진입이 아니라 B2 옵션·수량 확정 직후로 바뀌었다.**
배송지를 다 입력한 뒤 품절을 통보받는 상황을 피하기 위해서다 (decisions.md D-001).
이 호출이 성공해야 B4 배송지 화면으로 넘어간다.

```
B1 구매하기 → B2 옵션·수량 확정  ←★ 여기서 홀드 (POST /checkout-sessions)
           → B4 배송지 → B5 결제 화면(타이머) → 결제하기(/pay) → point3
```

> 🆕 **`/pay` 는 배송지가 없으면 400 (`SHIPPING_ADDRESS_REQUIRED`) 이다.** 결제 시점에
> `buyer_address` 를 `shipping` 스냅샷으로 굳히기 때문이다 (D-033). B4 를 건너뛰고
> B5 로 바로 들어오는 경로가 있다면 배송지 입력으로 되돌려야 한다.

> 🆕 **`/pay` 는 환불 계좌가 없어도 400 (`REFUND_ACCOUNT_REQUIRED`) 이다** (D-057).
> B5 에서 배송지와 함께 받는 필수 항목이고 **판매 유형을 가리지 않는다.**
> 두 코드는 갈라서 다뤄야 한다 — 되돌릴 화면이 서로 다르다.

**타이머는 B4 부터 보여야 한다.** 홀드가 B4 이전에 시작되므로,
B5 에서만 타이머를 띄우면 사용자는 이미 흘러간 시간을 모른다.

```json
// Request
{ "productId": 12, "optionId": 100, "quantity": 1 }

// 201
{
  "sessionId": "cs_01JB...",
  "holdExpiresAt": "2026-09-01T14:15:00+09:00",
  "remainingSeconds": 900,
  "item": { "title": "아크릴 스탠드", "optionName": "옵션 A", "quantity": 1 },
  "totalPrice": 32000,
  "shippingScheduleText": "1차 8/20, 2차 8/25 · 택배",
  "refundPolicyUrl": "..."
}
```

**서버 동작**

- 판매 폼 단위 조건부 UPDATE로 재고 확보. 영향 행 0이면 품절
- 홀드 만료 30분
- 데드락·락 타임아웃은 서버가 3회 자동 재시도
- 🆕 **같은 폼을 다시 담으면 이전 홀드를 풀고 새로 잡는다** (D-073). 이전 세션 화면은 조회하면 `EXPIRED`,
  결제하면 `HOLD_EXPIRED` 라 30분 만료와 같은 처리로 충분하다. 프론트는 늘 마지막에 받은 `sessionToken` 을 쓴다.
  이전 세션에 다른 폼이 같이 담겨 있었으면 그 묶음이 통째로 풀린다(배송비가 묶음당 1회라서). 새로 잡다가
  품절이면 이전 홀드는 그대로 남는다
- 🆕 같은 담기가 동시에 여러 번 와도 홀드는 한 벌이고 같은 `sessionToken` 이 돌아온다 (D-077). 구매자 단위로 한 줄로 처리한다

🆕 **`holdExpiresAt` 타이머 UI는 필수다.** 원본에 "UI 없음 · 디자인 추가 필요"로 되어 있으나,
표시하지 않으면 사용자가 만료 사유를 알 수 없다.

### 실패 응답 — 코드별로 재시도 가능 여부가 다르다 🆕

```json
{
  "code": "OUT_OF_STOCK",
  "message": "품절되었습니다.",
  "recruitedCount": 100,
  "stock": 0
}
```

| code | HTTP | 재시도 | 화면 |
|---|---|---|---|
| `OUT_OF_STOCK` | 409 | 불가 | 품절 안내 |
| `SALE_CLOSED` | 409 | 불가 | 마감 안내 |
| `SALE_PAUSED` | 409 | 불가 | 일시중지 안내 (D-056. **마감 안내로 묶지 않는다** — 다시 열릴 판매다) |
| `MAX_PER_USER_EXCEEDED` | 409 | 불가 | 수량 조정 |
| `ACTIVE_SESSION_EXISTS` | 409 | — | 기존 세션으로 이어가기 |
| `CHECKOUT_PAYMENT_IN_PROGRESS` 🆕 | 409 | 결제를 마친 뒤 | 같은 폼을 결제창까지 가져간 주문이 있다 (D-073). 서버 메시지를 그대로 보여 주면 된다 |
| `TEMPORARY_ERROR` | 503 | **가능** | 일시 오류 + 재시도 버튼 |

마지막을 나머지와 같은 메시지로 묶으면, 재시도하면 성공할 사용자가 포기한다.

### `POST /checkout-sessions/{id}/release` — 이탈 시 해제 (멱등)

`pagehide` + `sendBeacon`으로 호출. 쿠키 인증 전제.

⚠️ **신뢰할 수 없는 경로다.** 브라우저 강제 종료·앱 전환 시 전송되지 않는다.
반드시 서버에 **만료 배치**가 있어야 하며, `/release`는 재고 회전을 앞당기는 최적화일 뿐이다.

⚠️ `sendBeacon`은 커스텀 헤더를 못 싣는다. CSRF 방어와 충돌하지 않도록
이 엔드포인트는 Origin 헤더 검증만으로 처리하거나 토큰을 body에 싣는다.

### `POST /checkout-sessions/{id}/pay` — 결제하기

```json
// 200
{
  "sessionId": "pymt_sess-019f...",
  "orderToken": "ord_01JB...",
  "amount": 60000,
  "clientId": "client-...",
  "payerId": "payer:01JB..."
}
```

| 필드 | 뜻 |
|---|---|
| `sessionId` | point3 결제창 세션. SDK `requestPayment` 의 `orderId` 자리에 넣는다. **우리 `sessionToken`(`cs_xxx`) 과 다른 값이다** |
| `orderToken` | 이 주문을 가리키는 우리 토큰. 복귀 주소와 승인 · 조회 · 2차금에 계속 쓴다 |
| `amount` | 청구액(원). **표시용이다** — 검증은 서버가 DB 값으로 한다 |
| `clientId` | point3 브라우저용 키. 공개돼도 되는 값이다 (서버 API 토큰과 별개) |
| `payerId` | 저장된 결제자 식별값. SDK `customerKey` 로 넘긴다. 없으면 `null` — 그때는 `'ANONYMOUS'` |

`successUrl` · `failUrl` 은 응답에 없다. **프론트가 `orderToken` 으로 만든다.**

```
successUrl = https://moeum.com/orders/{orderToken}?p3=ok
failUrl    = https://moeum.com/orders/{orderToken}?p3=fail
```

⚠️ `orderName` 도 응답에 없다. point3 는 세션의 상품명과 일치하는 값을 요구하는데(point3-api 5절),
서버는 세션을 만들 때 "대표 상품명 + 외 N건" 으로 만든다(`PaymentWriter.productNameOf`).
프론트가 같은 문자열을 만들어야 한다 — 응답에 실을지는 확인 필요.

**서버 동작**

- 홀드 유효성 재확인 → 만료면 `409 HOLD_EXPIRED`
- point3 세션 생성 실패(타임아웃 · 5xx 등) → `503 TEMPORARY_ERROR`. 결제창을 못 봤으니 돈은 안 나갔고 홀드도 그대로다 — 같은 버튼으로 다시 부르면 된다
- 🆕 몰려서 DB 커넥션을 못 얻어도 → `503 TEMPORARY_ERROR` (D-092). 그 단계는 아무것도 바꾸지 못했다 — 같은 버튼으로 다시 부르면 된다
- 배송지 · 환불 계좌 확인 → 없으면 `400 SHIPPING_ADDRESS_REQUIRED` · `400 REFUND_ACCOUNT_REQUIRED`
- 금액은 **서버가 DB에서 계산**한다. 요청에 금액을 받지 않는다
- point3 세션 생성 후 `payment(FIRST)` 저장

**결제창을 닫았다가 다시 누르면 (재결제)** 🆕

- 같은 `sessionToken` 으로 다시 부르면 된다. point3 세션은 **새로 만들고** `sessionId` 를 바꿔 끼운다
- 응답의 `orderToken` 은 **처음 발급한 값 그대로**다. 주문번호도 바뀌지 않는다
- 이전 `sessionId` 로는 승인이 거절된다 — 반드시 새 응답의 `sessionId` 로 결제창을 연다
- 승인 결과 대기 중(`CONFIRMING`)이면 `409 PAYMENT_IN_PROGRESS` — 이중 결제 방지
- 🆕 세션을 만드는 사이 다른 탭에서 승인이 시작되거나 끝났어도 `409 PAYMENT_IN_PROGRESS` 다 (D-076). 처리는 위와 같다
- 🆕 결제하기가 동시에 두 번 오면 **두 응답이 같다** — 먼저 붙은 세션의 `sessionId` · `orderToken` · `amount` 가 둘 다 내려간다 (D-077 · D-099).
  어느 응답으로 결제창을 열어도 된다. 같은 페이지에서 `requestPayment()` 를 두 번 부르면 SDK 가 두 번째를 `PAYMENT_REQUEST_IN_PROGRESS` 로 거절하니 무시하면 된다.
  그래도 결제하기 버튼은 응답이 올 때까지 막는다 — 첫 응답 **뒤에** 온 클릭은 재결제로 처리돼 세션이 바뀐다
- 🆕 이전 결제창에서 구매자가 이미 확정까지 마쳤으면 새 세션으로 바꾸지 않고 `409 PAYMENT_IN_PROGRESS` 다 (D-094). 그 결제는 이전 창의 confirm 이나 선제 조회가 승인한다 — `GET /orders/{orderToken}` 으로 결과를 보면 된다. 확정 전(본인인증 · 진행 중)이면 지금처럼 새 세션으로 바뀐다
- 🆕 이전 세션을 point3 에 물어보지 못하면 `503 TEMPORARY_ERROR` 다 (D-094). 같은 버튼으로 다시 부르면 된다
- 결제 페이지를 떠났다면 `GET /orders/{orderToken}` · `GET /me/orders/in-progress` 의 `sessionToken` 으로 부른다

프론트는 응답 값으로 SDK를 호출한다.

```js
const { sessionId, orderToken, clientId, payerId } = res;
const successUrl = `https://moeum.com/orders/${orderToken}?p3=ok`;
const failUrl    = `https://moeum.com/orders/${orderToken}?p3=fail`;

const widgets = Point3Payments(clientId).widgets({ customerKey: payerId ?? 'ANONYMOUS' });
await widgets.setAmount({ currency: 'KRW', value: 1 });   // 호환용 고정값
await widgets.requestPayment({ orderId: sessionId, orderName, successUrl, failUrl });
```

---

## 7. 복귀 페이지 (successUrl / failUrl)

### 🆕 `POST /orders/{orderToken}/confirm` — 승인 확정

successUrl 도달 후 **반드시 호출**해야 결제가 완료된다.

```json
// Request
{ "sessionId": "pymt_sess-019f...", "payerId": "payer:01JB..." }

// 200 — 확정 성공
{ "status": "PAID", "paidAmount": 32000 }

// 200 — 확정 실패
{ "status": "FAILED", "failReason": "PAYER_DEACTIVATED" }

// 202 — 결과 불명 (타임아웃 · 5xx)
{ "status": "CONFIRMING" }
```

| 필드 | 값 |
|---|---|
| `sessionId` | **필수.** successUrl 쿼리의 `orderId` 를 그대로 넣는다 (point3 는 `sessionId` 를 `orderId` 이름으로 돌려준다). 서버가 저장해 둔 값과 대조만 한다 — 비면 `400` |
| `payerId` | successUrl 쿼리의 `payerId`. 없어도 된다. 받은 문자열을 그대로 넘긴다 — 접두사를 떼거나 대소문자를 바꾸면 다음 결제의 인증 생략이 동작하지 않는다 |

**서버 동작**

1. 검증: 소유권(`order.userId == session.userId`) · 중복 진입 · `sessionId` 일치 · 홀드 유효성
2. `CAPTURE_PENDING` 커밋 (트랜잭션 종료)
3. **트랜잭션 밖에서** point3 승인 API 호출
4. `captured` → 확정 + 홀드 커밋 + Outbox 적재
5. 4xx → `FAILED` + 홀드 해제
6. **5xx · 타임아웃 → 아무것도 되돌리지 않고 `202 CONFIRMING`**

**멱등하다.** 이미 `PAID`면 그대로 `200 PAID`를 반환한다.
**이미 승인 요청이 나간 건(`CAPTURE_PENDING`)이면 승인을 다시 부르지 않고 `202 CONFIRMING`** 을 반환한다 (D-075).
결과 불명 뒤에 다시 눌러도 확정은 대사 배치가 한다 — 프론트는 폴링만 한다.

🆕 **`503 TEMPORARY_ERROR` 는 승인을 부르기 전에 DB 커넥션을 못 얻었다는 뜻이다** (D-092). `CAPTURE_PENDING` 도 커밋되지 않았다.
이때만 confirm 을 한 번 더 보내도 된다. 보내지 않고 폴링해도 선제 조회(D-091)가 30초 뒤 이어받는다.
승인이 끝난 뒤의 확정 · 실패 기록이 커넥션을 못 얻으면 503 이 아니라 `202 CONFIRMING` 이다 — 돈이 나갔을 수 있다.

### `GET /orders/{orderToken}` — 조회 (읽기 전용)

인증 후 소유권 대조(`order.userId ≠ session.userId`면 403).

| 필드 | 화면 표시 | 비고 |
|---|---|---|
| `status` | 성공/실패 화면 분기 | 아래 표 참고 |
| `failReason?` | 실패 화면 문구 | 취소/한도/만료 구분 |
| `paidAmount` | 결제 금액 확인 | 서버가 PG 승인 결과와 대조한 값 |
| `orders[]` 🆕 | B8 상품 목록 · 폼별 진행 배지 | 폼 단위다. `status` 가 `orders.status` 라 폼마다 다르다 (D-049 · D-051) |
| `orders[].items[]` 🆕 | 옵션 · 수량 · 금액 | 주문 시점 스냅샷 (D-010) |
| `canceled` / `refundedAmount` | 취소 내역 | 취소해도 `status` 는 `PAID` 다 (D-036) |
| `canceledBy` 🆕 | 취소 안내 문구 분기 | `BUYER` · `SELLER` · `SYSTEM`. 확정된 취소가 없으면 `null` (D-051) |
| `pendingReason` | 미완료 화면 분기 | `AWAITING_PAYMENT`(결제창 미완료 → 이어서 결제) · `CONFIRMING`(승인 대기 → 폴링만) |
| `sessionToken` 🆕 | "결제 이어하기" 버튼 | **1차금이 `AWAITING_PAYMENT` 일 때만** 채워진다. `POST /checkout-sessions/{sessionToken}/pay` 로 새 결제창을 연다. 그 외엔 `null` |

⚠️ **`status` 가 `PAID` 가 아니면 결제 완료 화면을 그리지 않는다.** 결제창을 닫은 주문도
`orders[].status` 는 `CREATED` 로 내려온다 — 진행 단계는 `status` 를 먼저 보고 그린다.

⚠️ **이 API에서 승인을 시도하면 안 된다.** 폴링 대상이므로 부작용이 없어야 한다.

### status 값과 프론트 규약 ⚠️

| status | 의미 | 프론트 |
|---|---|---|
| `PAID` | 확정 성공 | 완료 화면 |
| `FAILED` | 확정 실패 · 주문 시간 만료 | 실패 화면 + **다시 주문하기**. 1차금은 홀드가 풀려 같은 주문으로 재결제할 수 없다 (2차금은 같은 `orderToken` 으로 재결제) |
| `CONFIRMING` | **결과 불명 — 확인 중** | 폴링 3초. **결제 버튼 노출 금지** |
| `EXPIRED` | ⚠️ 별도 값으로 내려오지 않는다 | 만료된 주문은 `FAILED` + 만료 문구로 내려온다 |
| `CANCELED` | 취소됨 | 취소 내역 |

**실패 화면은 서버가 `FAILED`라고 명시했을 때만 띄운다.**
네트워크 에러 · 500 · 응답 없음은 전부 `CONFIRMING`으로 취급하고 폴링한다.

프론트는 승인을 재요청하지 않는다. `#8 confirm`은 한 번만, 이후는 `#9`로 조회만 반복한다.

확인 중 화면에 "이 화면을 닫아도 결제는 정상 처리됩니다"를 명시한다.
2분 폴링해도 미확정이면 "확인 지연" 안내 + 주문 내역 보기 / 문의하기.

---

## 8. 2차금 결제 (B9 · B10) 🆕

결제는 1차금(B5) · 2차금(B9/B10) 총 2건이다.
2차 결제 시점에 상품 잔금과 배송비를 **한 번의 PG 트랜잭션으로 함께** 청구한다.

```
2차 결제 청구 총액 = SUM(주문 항목별 deposit2Amount) + 배송비 1회
```

⚠️ 배송비는 **묶음당 1회**다. 주문 항목 수·수량과 무관하게 한 번만 더한다.
폼에 정한 배송비가 있으면 그것, 없으면 셀러 기본값이고, 묶음에 폼이 여럿이면 가장 큰 값이다 (D-053).
`seller.freeShippingOver` 이상이면 0이 된다.

두 항목을 나누는 이유는 개념(상품 잔금 vs 배송비)이 다르기 때문이고, 청구는 한 번에 합쳐서 이뤄진다.

### `GET /orders/{orderToken}/second-payment` — 2차금 상태 조회 (읽기 전용)

**청구 금액을 주는 API 가 아니다.** 응답은 `#9 GET /orders/{orderToken}` 과 **같은 구조**이고,
값이 2차금 기준일 뿐이다. 금액은 아래 ⚠️ 를 본다.

```json
// 200 — 청구됐고 아직 결제창을 열지 않았다 (또는 열고 닫았다)
{
  "orderToken": "ord_AY5i...",
  "status": "PENDING",
  "pendingReason": "AWAITING_PAYMENT",
  "sessionToken": null,
  "message": "결제가 완료되지 않았습니다. 결제를 이어서 진행해 주세요.",
  "canceled": false,
  "refundedAmount": 0,
  "canceledBy": null,
  "orders": [ ... ]   // #9 의 orders[] 와 같다
}
```

| 상황 | 응답 | 프론트 |
|---|---|---|
| 청구됐고 결제 전 · 결제창을 닫음 | `PENDING` + `AWAITING_PAYMENT` | 결제 버튼 → `POST /second-payment` |
| 승인 결과 대기 | `PENDING` + `CONFIRMING` | 폴링만. **결제 버튼 노출 금지** |
| 결제 완료 | `PAID` | 완료 화면 |
| 승인 실패 | `FAILED` | **같은 `orderToken` 으로 다시 결제** (1차금과 다르다) |
| 청구 전 (입고 전 · 2차금 0원 · 2차금 없는 묶음) | `404 PAYMENT_NOT_FOUND` | 2차금 화면을 띄우지 않는다 |
| 남의 주문 | `403 FORBIDDEN` | |
| 없는 토큰 | `404 ORDER_GROUP_NOT_FOUND` | |

- `sessionToken` 은 **항상 `null`** 이다. 1차금 이어하기 전용이고, 2차금은 `orderToken` 으로 `POST /second-payment` 를 다시 부른다.
- 결제창을 열기 전에도 `404` 가 아니다 (10-11 수정). 그 전에는 청구가 됐는데도 `404` 가 나왔다.
- 부작용이 없다. 몇 번을 불러도 결제 행이 생기거나 상태가 바뀌지 않는다.

> ⚠️ **청구 금액은 여기 없다.** 화면에 띄울 금액은 둘 중 하나에서 받는다.
> - 결제 전 안내: `GET /me/orders` 의 `secondPaymentAmount`(잔금 + 배송비). 내역을 펼칠 때만
>   `shippingFee` 를 쓴다 — **이미 들어 있으니 더하지 않는다**
> - 결제창 직전: `POST /second-payment` 응답의 `amount` — 실제로 청구되는 값이다

### `POST /orders/{orderToken}/second-payment`

응답은 `#7 /pay`의 `pgParams`와 **동일한 구조**다.
승인 확정도 `#8 confirm`을 그대로 쓴다(`phase=SECOND`).

**서버는 1차금과 같은 결제 엔진을 재사용한다.** `phase`만 다르다.

**전제 조건:** 주문이 `ARRIVED` 상태여야 한다. 아니면 `409 NOT_ARRIVED`.

> ⚠️ 저장된 `payerId`만으로 서버가 결제를 승인하는 기능은 point3에 없다.
> `payerId`는 인증 단계를 줄일 뿐 결제창 자체는 뜬다.
> 화면 문구를 "승인하기"가 아니라 "16,500원 결제하기"로 할 것.

---

## 9. 서버 내부 규칙 (프론트는 몰라도 됨)

API 표면 뒤에서 서버가 지키는 것들. 자세한 내용은 `docs/payment-flow.md`.

**트랜잭션 경계**

| 구간 | TX |
|---|---|
| 재고 홀드 + 세션 생성 | TX1 |
| point3 세션 생성 API | **TX 밖** |
| `payment` 저장 | TX2 |
| 검증 + `CAPTURE_PENDING` | TX3 |
| point3 승인 API | **TX 밖** |
| 확정 + 홀드 커밋 + Outbox | TX4 |

**배치**

| 배치 | 주기 | 역할 |
|---|---|---|
| 승인 대사 | 30초 | `CAPTURE_PENDING` 조회 후 확정. **없으면 미수금 발생** |
| 홀드 만료 | 1분 | 만료 홀드 회수. `CAPTURE_PENDING` 건은 **제외** |
| Outbox 릴레이 | 1초 | 알림톡 발송 |

**절대 규칙**

- 외부 API를 `@Transactional` 안에 두지 않는다
- 4xx와 5xx를 같은 catch로 잡지 않는다
- 결과가 불확실하면 되돌리지 않는다
- 승인 호출 전에 `CAPTURE_PENDING`을 커밋한다
- 금액은 항상 DB 값을 쓴다
- `captured` 확인 전에 상품을 지급하지 않는다

---

## 10. 원본 「백엔드와 확정할 것」에 대한 답

| # | 항목 | 답 |
|---|---|---|
| ① | 도메인 구성 | 인프라 담당과 함께. `same-site` 서브도메인 권장 |
| ② | status enum 값 목록 | **7번 표 확정.** `PAID / FAILED / CONFIRMING / EXPIRED / CANCELED` |
| ③ | 옵션별 재고 관리 | ~~안 한다~~ → **한다 (D-054, 2026-09-14).** 옵션마다 `stock` 을 넣으면 옵션 재고, 비우면 폼 재고. `/availability` 의 `options[].stock` 이 스티퍼 상한 |
| ④ | 배송지 단일 vs 주소록 | **단일.** 묶음 배송이라 주문당 하나 |
| ⑤ | 날짜·금액 포맷 주체 | **서버가 문자열로 내려준다.** 원시값도 함께 보내 프론트가 선택 가능 |
| ⑥ | B1 헤드라인 가격 표기 | 옵션 간 1차금이 다르면 `~부터` 표기. `options[0].deposit1Amount` 기준 |
| ⑦ | shippingFee 정책 | ⚠️ **폼 단위 · 주문 묶음당 1회 (D-053).** 폼에 정한 값이 없으면 셀러 기본값. 묶음에 폼이 여럿이면 최대값. 옵션별이 아니다. 공동구매는 2차금, 단독 판매는 1차금에 합산 (D-046) |
| ⑧ | 카카오 앱 등록 정보 | **서버가 갖는다.** `client_id` · `redirect_uri` · `client_secret` 전부 서버 환경변수 |
| ⑨ | 카카오 프로필 활용 범위 | 닉네임만 사용. `recipientName`은 **별도 입력** |
| ⑩ | 세션 갱신 노출 | **노출 안 함.** 서버가 판단해 갱신, 만료면 401. 별도 엔드포인트 불필요 |
| ⑪ | CSRF 심화 방어 | `SameSite=Lax` + **Origin 헤더 검증**. CSRF 토큰까지는 과함 |

---

## 11. 프론트에 요청할 변경 사항

1. 🆕 **`POST /orders/{orderToken}/confirm` 추가** — 없으면 결제가 완료되지 않음
2. ⚠️ **"CONFIRMING(웹훅 미도달)" 표현 정정** — point3는 웹훅이 없고 서버가 직접 승인 호출
3. ⚠️ **`CONFIRMING` 상태의 프론트 규약 명시** — 폴링, 결제 버튼 숨김, 이탈 안내
4. 🆕 **2차금 엔드포인트 2개 추가** — B9 · B10 화면이 있으나 API 없음
5. 🆕 **`holdExpiresAt` 타이머 UI 추가** — 만료 사유를 알 수 없음
6. ~~⚠️ `options[].stock` 제거~~ → 🆕 **`/availability` 의 `options[].stock` 을 스티퍼 상한으로** (D-054). 상품 정적 응답에는 여전히 없다
7. 🆕 **실패 응답의 `code` 세분화** — 재시도 가능/불가 구분
8. ⚠️ **`/release` 실패 대비 명시** — 서버 만료 배치가 최종 안전망
9. ⚠️ **`options[].shippingFee` · `options[].totalAmount` 제거** — 배송비는 묶음당 1회.
   옵션에는 `optionAmount`(= `deposit1 + deposit2`)만 두고, 배송비는 `seller.shippingFee` 로 받는다.
   🆕 그 값은 폼에 정한 배송비가 반영된 것이다 (D-053) — 셀러 페이지의 배송비와 다를 수 있다
10. ⚠️ **재고 홀드 시점 변경: B5 진입 → B2 옵션·수량 확정 직후.**
    `POST /checkout-sessions` 를 B2 에서 부르고, 성공해야 B4 로 넘어간다.
    **타이머(`holdExpiresAt`)를 B4 배송지 화면부터** 표시해야 한다 — B5 에서만 띄우면
    사용자는 이미 흘러간 시간을 모른 채 만료를 맞는다
