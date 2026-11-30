package com.example.demo.costume;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

// C21 코스튬 상점: 값 = 그 나라 1인당 GDP × PRICE_RATE ÷ 100 (달러, 화면은 한국 체감 원)
//   부위(모자·머리·옷)마다 하나씩만 착용
//   IMAGE_PATH = 동현님 costumeData.js 의 상품 코드 (HAIR_01, TOP_01, HAT_01 …)
@Service
public class CostumeService {

	private static final double DEFAULT_GDP = 10000;
	private static final double KRW = 850.0;
	// 탈것 가격 (11/30 변경)
	//   UFO 만 한국 체감 10억 원으로 고정 (그 나라 물가로 환산 → 어느 나라에서든 화면에는 약 10억 원)
	//   나머지 5종은 모자·머리·옷처럼 그 나라 1인당 GDP × 배율 ÷ 100 (달러) → 나라·시대 소득에 맞춰 달라짐
	//   순서는 항상 자전거 < 오토바이 < 말 < 자동차 < 슈퍼카 < UFO (아래 ridePrice 가 보장)
	private static final String UFO = "RIDE_05";
	private static final double UFO_TARGET_WON = 1_000_000_000.0;
	// 싼 것부터 순서대로 (이 순서가 가격 순서)
	private static final List<String> RIDE_ORDER = List.of("RIDE_01", "RIDE_02", "RIDE_03", "RIDE_06", "RIDE_04");
	// 배율 = 1인당 GDP 의 몇 % (한국 2020년대 1인당 GDP 약 3.3만 달러에서 예전 고정 가격과 비슷하게 맞춘 값)
	private static final Map<String, Double> RIDE_RATE = Map.of(
			"RIDE_01", 1.3,     // 자전거 (한국 약 50만 원)
			"RIDE_02", 13.0,    // 오토바이 (약 500만 원)
			"RIDE_03", 40.0,    // 말 (약 1,500만 원)
			"RIDE_06", 92.0,    // 자동차 (약 3,500만 원)
			"RIDE_04", 525.0    // 슈퍼카 (약 2억 원)
	);

	// DB 부위 → 마을 그림(Village costume)의 이름
	private static final Map<String, String> WEAR_KEY = Map.of(
			"HAIR", "hair", "CLOTHES", "top", "HAT", "hat", "RIDE", "ride");

	// 탈것 나이 제한 (화면 CostumeSheet 잠금 표시와 같은 기준)
	private static final Map<String, Integer> MIN_AGE = Map.of(
			"RIDE_01", 7, "RIDE_03", 15, "RIDE_02", 18, "RIDE_06", 19, "RIDE_04", 19, "RIDE_05", 20);

	private CostumeDAO dao;

	public CostumeService(CostumeDAO dao) {
		this.dao = dao;
	}

	// 내 인생이면 인생 정보, 아니면 null (회원 인생은 회원 번호, 비회원 인생은 guestToken 으로 확인)
	public CostumeLifeDTO myLife(int lifeId, Integer memberId, String guestToken) {
		CostumeLifeDTO life = dao.selectLife(lifeId);
		if (life == null) return null;
		if (life.getMemberId() != null) {
			return life.getMemberId().equals(memberId) ? life : null;
		}
		return life.getGuestToken() != null && life.getGuestToken().equals(guestToken) ? life : null;
	}

	// 엔진(EngineService.toPpp)과 동일한 구매력(PPP) 환산식
	private double toPpp(double usd) {
		double p = Math.max(1.0, usd);
		for (int i = 0; i < 30; i++) {
			double factor = Math.max(0.22, Math.min(1.25, 0.11 * Math.sqrt(p / 1000.0)));
			p = usd / factor;
		}
		return p;
	}

	private long priceOf(CostumeLifeDTO life, CostumeDTO c) {
		double gdp = life.getGdpPerCapita() == null ? DEFAULT_GDP : life.getGdpPerCapita();
		String look = c.getLook();
		if (UFO.equals(look) || RIDE_RATE.containsKey(look)) {
			return ridePrice(look, gdp);
		}
		return Math.max(1L, Math.round(gdp * c.getPriceRate() / 100));
	}

	// UFO: 한국 체감 10억 원을 그 나라 물가(구매력)로 환산한 달러
	private long ufoPrice(double gdp) {
		double krwPerUsd = toPpp(gdp) / gdp * KRW;
		return Math.max(1L, Math.round(UFO_TARGET_WON / krwPerUsd));
	}

	// 탈것 가격: UFO 는 고정, 나머지 5종은 GDP 기준
	//   1) 5종을 싼 순서대로 계산하면서 앞 것보다 최소 1달러 비싸게 (반올림으로 같아지는 일 방지)
	//   2) 가장 비싼 슈퍼카가 UFO 이상이 되는 나라가 있으면 5종을 같은 비율로 줄여 슈퍼카를 UFO 의 절반으로
	//      (지금 배율로는 슈퍼카가 1인당 GDP 의 약 5배, UFO 는 최소 약 14배라 실제로 줄어드는 일은 없음, 안전장치)
	private long ridePrice(String look, double gdp) {
		long ufo = ufoPrice(gdp);
		if (UFO.equals(look)) return ufo;
		double top = gdp * RIDE_RATE.get("RIDE_04") / 100;
		double scale = top >= ufo ? (ufo * 0.5) / top : 1.0;
		long prev = 0;
		for (String key : RIDE_ORDER) {
			long p = Math.max(prev + 1, Math.round(gdp * RIDE_RATE.get(key) / 100 * scale));
			if (key.equals(look)) return p;
			prev = p;
		}
		return 1L;
	}

	// 목록 { assets, wear: {hair, top, hat}, items }  (wear 는 Village costume 에 그대로 넘기면 됨)
	public Map<String, Object> list(CostumeLifeDTO life) {
		List<CostumeDTO> items = dao.selectCostumes(life.getLifeId());
		Map<String, String> wear = new HashMap<>();
		for (CostumeDTO c : items) {
			c.setPrice(priceOf(life, c));
			if ("Y".equals(c.getEquipped())) wear.put(WEAR_KEY.get(c.getPart()), c.getLook());
		}
		// 같은 부위 내에서 실제 계산된 가격 오름차순으로 정렬 (DB PRICE_RATE 순서와 달라도 가격순 보장)
		items.sort(Comparator.comparing(CostumeDTO::getPart, Comparator.nullsLast(String::compareTo))
				.thenComparingLong(CostumeDTO::getPrice)
				.thenComparingInt(CostumeDTO::getCostumeId));
		Map<String, Object> result = new HashMap<>();
		result.put("assets", life.getAssets());
		result.put("wear", wear);
		result.put("items", items);
		return result;
	}

	// 사기 → 같은 부위 벗고 바로 착용. 문제 있으면 이유 문장, 성공하면 null
	@Transactional
	public String buy(CostumeLifeDTO life, int costumeId) {
		if (!"PLAYING".equals(life.getStatus())) return "진행 중인 인생에서만 살 수 있어요.";
		CostumeDTO c = dao.selectCostume(costumeId);
		if (c == null) return "없는 물건이에요.";
		int minAge = MIN_AGE.getOrDefault(c.getLook(), 0);
		if (life.getCurrentAge() < minAge) return minAge + "세부터 이용할 수 있어요.";
		if (dao.countOwned(life.getLifeId(), costumeId) > 0) return "이미 가진 물건이에요.";

		long price = priceOf(life, c);
		if (dao.payAssets(life.getLifeId(), price) == 0) return "돈이 모자라요.";

		dao.insertLifeCostume(life.getLifeId(), costumeId, price, life.getCurrentAge());
		dao.unequipPart(life.getLifeId(), c.getPart());
		dao.setEquipped(life.getLifeId(), costumeId, "Y");
		return null;
	}

	// 착용 (같은 부위에 입던 건 벗음)
	@Transactional
	public String equip(CostumeLifeDTO life, int costumeId) {
		if (!"PLAYING".equals(life.getStatus())) return "진행 중인 인생에서만 갈아입을 수 있어요.";
		CostumeDTO c = dao.selectCostume(costumeId);
		if (c == null || dao.countOwned(life.getLifeId(), costumeId) == 0) return "가진 것만 착용할 수 있어요.";
		int minAge = MIN_AGE.getOrDefault(c.getLook(), 0);
		if (life.getCurrentAge() < minAge) return minAge + "세부터 이용할 수 있어요.";
		dao.unequipPart(life.getLifeId(), c.getPart());
		dao.setEquipped(life.getLifeId(), costumeId, "Y");
		return null;
	}

	// 벗기 (그 부위는 기본 모습으로)
	public String unequip(CostumeLifeDTO life, int costumeId) {
		if (!"PLAYING".equals(life.getStatus())) return "진행 중인 인생에서만 갈아입을 수 있어요.";
		if (dao.setEquipped(life.getLifeId(), costumeId, "N") == 0) return "가진 것만 벗을 수 있어요.";
		return null;
	}
}
